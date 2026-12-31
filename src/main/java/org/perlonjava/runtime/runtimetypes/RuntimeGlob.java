package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.io.ClosedIOHandle;
import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.operators.WarnDie;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Stack;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.*;

/**
 * Represents a runtime typeglob in Perl. Typeglobs are special symbols that can represent
 * all types of Perl variables (scalars, arrays, hashes, subroutines, filehandles) with the same name.
 * This class provides methods to manipulate and interact with typeglobs in the runtime environment.
 */
public class RuntimeGlob extends RuntimeScalar implements RuntimeScalarReference {
    void replaceIOScalar(RuntimeScalar next) {
        if (IO == next) return;
        retainedIoGlob = null;
        IO = next;
    }

    /** Install a tied wrapper into the existing IO cell. */
    public void setTiedIOHandle(TieHandle handle) {
        if (IO == null) IO = new RuntimeScalar();
        installTiedIOHandle(IO, handle);
    }

    /** Install a tied wrapper into an aliased IO cell. */
    public static void installTiedIOHandle(RuntimeScalar ioCell, TieHandle handle) {
        if (ioCell == null) return;
        ioCell.type = RuntimeScalarType.TIED_SCALAR;
        ioCell.value = handle;
    }

    private void setLocalizedOriginalIO(RuntimeScalar next) {
        localizedOriginalIO = next;
    }

    /**
     * Select the value assigned to a typeglob.  A direct array expression is
     * consumed as a list here (not as the array's scalar element count), which
     * is why the traditional {@code local(*FH) = @_} idiom aliases the passed
     * glob rather than assigning the number of arguments.
     */
    public static RuntimeScalar assignmentScalar(RuntimeBase value) {
        if (value instanceof RuntimeArray array) {
            return array.getList().scalar();
        }
        if (value instanceof RuntimeList list) {
            return list.scalar();
        }
        return value.scalar();
    }

    /** Namespace slots retained by {@code delete $stash->{"Pkg::"}} until assigned to a new stash. */
    NamespaceMove namespaceMove;

    static final class NamespaceMove {
        final String sourcePrefix;
        final Map<String, RuntimeScalar> scalars;
        final Map<String, RuntimeArray> arrays;
        final Map<String, RuntimeHash> hashes;
        final Map<String, RuntimeScalar> codes;

        NamespaceMove(String sourcePrefix, Map<String, RuntimeScalar> scalars,
                      Map<String, RuntimeArray> arrays, Map<String, RuntimeHash> hashes,
                      Map<String, RuntimeScalar> codes) {
            this.sourcePrefix = sourcePrefix;
            this.scalars = scalars;
            this.arrays = arrays;
            this.hashes = hashes;
            this.codes = codes;
        }
    }

    @SuppressWarnings("unchecked")
    private static Stack<GlobSlotSnapshot> globSlotStack() {
        return (Stack<GlobSlotSnapshot>) (Stack<?>)
                PerlRuntime.current().executionState().globSlotStates;
    }

    public static boolean isLocalizedGlob(String globName) {
        Stack<GlobSlotSnapshot> globSlotStack = globSlotStack();
        for (int i = globSlotStack.size() - 1; i >= 0; i--) {
            if (java.util.Objects.equals(globSlotStack.get(i).globName(), globName)) {
                return true;
            }
        }
        return false;
    }

    /** Resolve a localized underscore ARRAY slot owned by the current call frame. */
    public static RuntimeArray localizedUnderscoreArrayForCurrentCall() {
        Stack<GlobSlotSnapshot> globSlotStack = globSlotStack();
        int currentArgsDepth = RuntimeCode.argsStackDepth();
        for (int i = globSlotStack.size() - 1; i >= 0; i--) {
            GlobSlotSnapshot snapshot = globSlotStack.get(i);
            String name = snapshot.globName();
            if (snapshot.argsStackDepth() == currentArgsDepth
                    && isUnderscoreGlobName(name)) {
                String canonicalName = GlobalVariable.resolveGlobAlias(name);
                RuntimeArray array = GlobalVariable.globalArrays.get(canonicalName);
                if (array != null) return array;
            }
        }
        return null;
    }

    /** True when this call itself localized {@code *_}, even with no ARRAY slot. */
    private static boolean isUnderscoreGlobLocalizedForCurrentCall() {
        int currentArgsDepth = RuntimeCode.argsStackDepth();
        for (int i = globSlotStack().size() - 1; i >= 0; i--) {
            GlobSlotSnapshot snapshot = globSlotStack().get(i);
            String name = snapshot.globName();
            if (snapshot.argsStackDepth() == currentArgsDepth
                    && isUnderscoreGlobName(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUnderscoreGlobName(String name) {
        if (name == null) return false;
        String canonicalName = GlobalVariable.resolveGlobAlias(name);
        return "_".equals(canonicalName) || "main::_".equals(canonicalName);
    }

    // The name of the typeglob
    public String globName;
    // A full typeglob assignment aliases the visible GV identity as well as
    // its slots.  NAME/PACKAGE keep reporting the destination's own symbol,
    // while ordinary stringification reports the assigned source GV.
    private String stringificationName;
    private String savedAggregateLookupName;
    public RuntimeScalar IO;
    // Keep an anonymous source glob alive when its IO slot is assigned into a
    // named glob (for example local *STDIN = $tempfile).  The named glob owns
    // the IO slot but must also retain the source until the assignment scope
    // ends, otherwise phantom fd recycling can close the live handle.
    private RuntimeGlob retainedIoGlob;
    // The IO slot displaced by local *GLOB.  A subsequent selective FORMAT
    // assignment must retain it: `local *FH = *OTHER{FORMAT}` does not replace
    // FH's filehandle.
    private RuntimeScalar localizedOriginalIO;
    // Local scalar slot for anonymous globs (when globName is null)
    RuntimeScalar scalarSlot;
    private PerlOwnerSlot generatedScalarSlotOwner;
    // Local array slot for anonymous globs (when globName is null)
    RuntimeArray arraySlot;
    private PerlOwnerSlot generatedArraySlotOwner;
    // Local hash slot for anonymous globs (when globName is null)
    RuntimeHash hashSlot;
    // Private storage used by arrow hash dereference on a localized GV.
    private RuntimeHash arrowHashSlot;
    // Local code slot for detached globs (from stash delete)
    public RuntimeScalar codeSlot;
    // True for named glob values copied into scalars.  Perl keeps such GV
    // values alive independently of later stash deletion, so slot access on
    // the saved scalar must consult these snapshots before global maps.
    private boolean slotSnapshot;
    // True for detached copies of the current named glob where the HASH slot
    // did not exist at copy time. A later `%{*$copy}` should vivify/share the
    // canonical GV hash, matching Perl's behavior for globs passed through @_.
    private boolean hashSlotAliasesNamedGlob;
    /** Owner identities for slots retained by a detached typeglob snapshot. */
    private List<PerlOwnerSlot> detachedComponentOwnerSlots;
    // Dynamic name override set by `*foo = $string` glob-as-scalar assignment.
    // Used to honor the `local *PKG::__ANON__ = 'name'` idiom (see SUPER.pm,
    // Try::Tiny, namespace::clean) — caller()/Sub::Util::subname report this
    // string in place of __ANON__ for anonymous subs whose CvSTASH is PKG.
    // See dev/modules/anon_sub_naming.md.
    public String nameOverride;

    /** Number of active scalar owner identities retaining this anonymous IO glob. */
    public int ioHolderCount() {
        return ownerSlotCount(PerlOwnerSlot.Kind.IO_RESOURCE_HOLDER);
    }

    private boolean ioDestructionDeferred;

    synchronized void deferDestructionUntilIoOwnersRelease() {
        ioDestructionDeferred = true;
    }

    synchronized boolean takeDeferredIoDestruction() {
        boolean deferred = ioDestructionDeferred;
        ioDestructionDeferred = false;
        return deferred;
    }

    synchronized void clearDeferredIoDestruction() {
        ioDestructionDeferred = false;
    }

    /** True when this glob's current IO was created by accept(). */
    public boolean acceptedSocket;

    /** True for the generated Symbol::GEN<n> globs, which are not stash slots. */
    public boolean symbolGensym;

    /**
     * Constructor for RuntimeGlob.
     * Initializes a new instance of the RuntimeGlob class with the specified glob name.
     *
     * @param globName The name of the typeglob.
     */
    public RuntimeGlob(String globName) {
        this.globName = globName;
        // Initialize the RuntimeScalar fields
        this.type = RuntimeScalarType.GLOB;
        this.value = this;
        this.IO = new RuntimeScalar();
    }

    private static boolean isStashGlobName(String name) {
        // Three-colon spellings are stashes for package names ending in a
        // single colon: `Organ:::` is the glob for Organ:, while `main:::`
        // is how the parser represents the : package in main.
        return name != null && name.endsWith("::");
    }

    /** `*^H` may reach the runtime with or without its implicit main:: prefix. */
    private static boolean isHintsGlobName(String name) {
        return name != null && (name.endsWith("\b") || name.endsWith("^H"));
    }

    /**
     * Creates a detached copy of this glob that has its own independent IO slot.
     * 
     * <p>This is crucial for the {@code do { local *GLOB; *GLOB }} pattern used to create
     * anonymous filehandles. When you do:
     * <pre>
     *   my $fh = do { local *FH; open FH, ...; *FH };
     * </pre>
     * The returned glob must retain the IO that was opened, even after the local scope
     * ends and restores the global *FH. This method creates a new RuntimeGlob that:
     * <ul>
     *   <li>Has the same globName (for stringification)</li>
     *   <li>Shares the CURRENT IO RuntimeScalar reference, so that opening a file
     *       on the original glob also affects this copy</li>
     * </ul>
     * 
     * <p><b>IMPORTANT:</b> The copy shares the same IO RuntimeScalar object as the
     * original at the time of copying. This means:
     * <ul>
     *   <li>If you call {@code setIO()} on the original, it modifies the shared IO in place,
     *       so the copy sees the change</li>
     *   <li>When {@code local} restores the original glob's IO reference (via
     *       {@code this.IO = savedIO}), the copy's IO reference is NOT affected because
     *       it's a separate field</li>
     * </ul>
     * 
     * <p>Subclasses (like RuntimeStashEntry) should override this to return the same
     * instance, preserving their special ref() behavior.
     *
     * @return A new RuntimeGlob with the same globName and IO reference.
     */
    public RuntimeGlob createDetachedCopy() {
        RuntimeGlob copy = new RuntimeGlob(this.globName);
        copy.stringificationName = this.stringificationName;
        copy.symbolGensym = this.symbolGensym;
        copy.slotSnapshot = true;
        copy.arrowHashSlot = this.arrowHashSlot;
        copy.savedAggregateLookupName = this.savedAggregateLookupName;
        String aggregateName = aggregateLookupName();
        copy.replaceIOScalar(this.IO);  // Share the current IO reference
        if (this.namespaceMove != null) {
            copy.retainDetachedNamespaceComponents(this.namespaceMove);
            return copy;
        }
        // A copied typeglob retains the CODE slot that was visible when it was
        // copied.  This matters for `my $glob = *name; undef *name; &$glob`.
        // Snapshot the container as well as its CV. `undef *name` clears the
        // live container in place, so retaining that same RuntimeScalar would
        // lose the captured code along with the stash entry.
        // Take the visible stash slot first. getGlobalCodeRef() can return a
        // compile-time pinned placeholder, whereas a copied typeglob must
        // capture the CV that is presently installed in its stash.
        RuntimeScalar visibleCode = GlobalVariable.globalCodeRefs.get(this.globName);
        if (visibleCode != null && visibleCode.value instanceof RuntimeCode code) {
            code.explicitlyMaterializedGlob = true;
        }
        copy.codeSlot = new RuntimeScalar(visibleCode != null
                ? visibleCode : GlobalVariable.getGlobalCodeRef(this.globName));
        copy.scalarSlot = symbolGensym
                ? this.scalarSlot : GlobalVariable.scalarSlots().get(this.globName);
        if (copy.scalarSlot == null) {
            copy.scalarSlot = new RuntimeScalar();
        }
        if (symbolGensym) {
            copy.arraySlot = this.arraySlot;
        } else if (GlobalVariable.existsGlobalArray(aggregateName)) {
            copy.arraySlot = GlobalVariable.getGlobalArray(aggregateName);
        }
        if (this.hashSlot != null) {
            copy.hashSlot = this.hashSlot;
            if (!GlobalVariable.existsGlobalHash(aggregateName)
                    && GlobalVariable.peekGlobalIO(this.globName) == this) {
                copy.hashSlotAliasesNamedGlob = true;
            }
        } else if (symbolGensym) {
            copy.hashSlot = this.hashSlot;
        } else if (GlobalVariable.existsGlobalHash(aggregateName) || isStashGlobName(aggregateName)) {
            copy.hashSlot = GlobalVariable.getGlobalHash(aggregateName);
        } else if (GlobalVariable.peekGlobalIO(this.globName) == this) {
            copy.hashSlotAliasesNamedGlob = true;
        }
        copy.retainDetachedComponentOwners();
        return copy;
    }

    private String aggregateLookupName() {
        return savedAggregateLookupName == null ? globName : savedAggregateLookupName;
    }

    /** True when this glob was copied as a snapshot rather than used as a live handle. */
    public boolean isSlotSnapshot() {
        return slotSnapshot;
    }

    /** Returns the CODE slot captured by a detached typeglob copy, if any. */
    public RuntimeScalar getSavedCodeSlot() {
        return slotSnapshot ? codeSlot : null;
    }

    /**
     * Creates a detached glob with pre-populated local slots.
     * Used by stash delete to return a glob that holds the old slot values
     * after they've been removed from GlobalVariable.
     * Uses globName=null so getGlobSlot() reads from local slots.
     */
    public static RuntimeGlob createDetachedWithSlots(
            RuntimeScalar scalar, RuntimeArray array, RuntimeHash hash, RuntimeGlob io,
            RuntimeScalar code) {
        RuntimeGlob glob = new RuntimeGlob(null);
        glob.scalarSlot = scalar != null ? scalar : new RuntimeScalar();
        glob.arraySlot = array;
        glob.hashSlot = hash;
        glob.codeSlot = code;
        if (io != null) {
            glob.replaceIOScalar(io.IO);
        }
        glob.retainDetachedComponentOwners();
        return glob;
    }

    private void setGeneratedArraySlot(RuntimeArray array) {
        RuntimeArray previous = arraySlot;
        if (previous == array) return;
        arraySlot = array;
        if (array != null) {
            if (generatedArraySlotOwner == null) {
                generatedArraySlotOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.GLOB_COMPONENT_SLOT);
            }
            generatedArraySlotOwner.acquireGlobComponentIdentity(this, array, true);
        } else if (generatedArraySlotOwner != null) {
            PerlOwnerSlot owner = generatedArraySlotOwner;
            generatedArraySlotOwner = null;
            owner.release();
        }
        if (previous != null && !previous.isPerlDestroyed() && !previous.hasCurrentPerlStorageOwner()) {
            MortalList.pushMark();
            try {
                MortalList.scopeExitCleanupArray(previous);
            } finally {
                MortalList.popAndFlush();
            }
        }
    }

    private void setGeneratedScalarSlot(RuntimeScalar scalar) {
        RuntimeScalar previous = scalarSlot;
        if (previous == scalar && (scalar == null || generatedScalarSlotOwner != null)) return;
        scalarSlot = scalar;
        if (scalar != null) {
            if (generatedScalarSlotOwner == null) {
                generatedScalarSlotOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.GLOB_COMPONENT_SLOT);
            }
            generatedScalarSlotOwner.acquireGlobComponentIdentity(this, scalar, true);
            scalar.refreshUntrackedReferenceOwner();
        } else if (generatedScalarSlotOwner != null) {
            PerlOwnerSlot owner = generatedScalarSlotOwner;
            generatedScalarSlotOwner = null;
            owner.release();
        }
        if (previous != null && previous != scalar) {
            previous.refreshUntrackedReferenceOwner();
            if (!previous.hasPerlStrongOwnerIdentity() && !MyVarCleanupStack.isRegistered(previous)) {
                RuntimeScalar.scopeExitCleanup(previous);
            }
        }
    }

    boolean hasGeneratedComponentSlotOwner() {
        return generatedArraySlotOwner != null || generatedScalarSlotOwner != null;
    }

    void releaseGeneratedSlots() {
        if (generatedArraySlotOwner != null) setGeneratedArraySlot(null);
        if (generatedScalarSlotOwner != null) setGeneratedScalarSlot(null);
    }

    private void retainDetachedComponentOwners() {
        retainDetachedComponentOwner(scalarSlot);
        retainDetachedComponentOwner(arraySlot);
        retainDetachedComponentOwner(hashSlot);
        retainDetachedComponentOwner(arrowHashSlot);
        retainDetachedComponentOwner(codeSlot);
        if (IO != null && IO != this) retainDetachedComponentOwner(IO);
    }

    private void retainDetachedNamespaceComponents(NamespaceMove move) {
        namespaceMove = move;
        for (RuntimeScalar scalar : move.scalars.values()) {
            retainDetachedComponentOwner(scalar);
        }
        for (RuntimeArray array : move.arrays.values()) {
            retainDetachedComponentOwner(array);
        }
        for (RuntimeHash hash : move.hashes.values()) {
            retainDetachedComponentOwner(hash);
        }
        for (RuntimeScalar code : move.codes.values()) {
            retainDetachedComponentOwner(code);
        }
    }

    private void retainDetachedComponentOwner(RuntimeBase component) {
        if (component == null) return;
        PerlOwnerSlot ownerSlot = new PerlOwnerSlot(PerlOwnerSlot.Kind.GLOB_COMPONENT_SLOT);
        ownerSlot.acquireGlobComponentIdentity(this, component, symbolGensym && component == arraySlot);
        if (detachedComponentOwnerSlots == null) detachedComponentOwnerSlots = new java.util.ArrayList<>();
        detachedComponentOwnerSlots.add(ownerSlot);
    }

    boolean retainsDetachedComponents() {
        return detachedComponentOwnerSlots != null && !detachedComponentOwnerSlots.isEmpty();
    }

    /** Release snapshot slots when the final scalar value owner leaves this glob. */
    synchronized void releaseDetachedComponentsIfUnowned() {
        if (!retainsDetachedComponents()
                || ownerSlotCount(PerlOwnerSlot.Kind.GLOB_VALUE) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.STASH_NAMESPACE_MOVE) != 0) return;
        List<PerlOwnerSlot> owners = detachedComponentOwnerSlots;
        detachedComponentOwnerSlots = null;
        namespaceMove = null;
        List<RuntimeBase> components = new java.util.ArrayList<>(owners.size());
        for (PerlOwnerSlot owner : owners) {
            RuntimeBase component = owner.referent();
            if (component != null) components.add(component);
            owner.release();
        }
        for (RuntimeBase component : components) {
            if (component instanceof RuntimeScalar scalar) {
                scalar.refreshUntrackedReferenceOwner();
                if (!scalar.hasPerlStrongOwnerIdentity()
                        && !MyVarCleanupStack.isRegistered(scalar)) {
                    RuntimeScalar.scopeExitCleanup(scalar);
                }
            } else if (!component.hasPerlStrongOwnerIdentity()
                    && !MyVarCleanupStack.isRegistered(component)) {
                if (component instanceof RuntimeArray array) {
                    MortalList.scopeExitCleanupArray(array);
                } else if (component instanceof RuntimeHash hash) {
                    MortalList.scopeExitCleanupHash(hash);
                }
            }
        }
        MortalList.flush();
    }

    static RuntimeGlob createDetachedNamespaceMove(NamespaceMove move) {
        RuntimeGlob glob = new RuntimeGlob(move.sourcePrefix);
        glob.slotSnapshot = true;
        glob.retainDetachedNamespaceComponents(move);
        return glob;
    }

    /**
     * True when {@code code}'s package/sub pair matches the FQN of the glob slot
     * (e.g. anonymous sub compiled in {@code Pkg} with a wrong lexical subName of
     * {@code name} for {@code *Pkg::name = $cr}).
     */
    private static boolean coderefFqMatchesGlob(RuntimeCode code, String globName) {
        if (code.packageName == null
                || code.subName == null
                || code.subName.isEmpty()
                || "__ANON__".equals(code.subName)) {
            return false;
        }
        return (code.packageName + "::" + code.subName).equals(globName);
    }

    /**
     * Records stash-slot metadata for a coderef bound to a fully qualified glob
     * ({@code *Pkg::name = $cr} or {@code *{'Pkg::name'} = $cr}). Used by
     * {@link #set(RuntimeScalar)} and {@link RuntimeStashEntry#set}.
     */
    public static void attachCoderefToNamedGlob(RuntimeCode newCode, String globName) {
        if (newCode == null || globName == null) {
            return;
        }
        boolean anonLike =
                newCode.subName == null
                        || newCode.subName.isEmpty()
                        || "__ANON__".equals(newCode.subName);
        // Anonymous-ish installs: no real "sub name {}" declaration (isDeclared), or
        // CvNAME empty/__ANON__. A coderef whose FQN matches the target glob but was
        // not declared as that sub still behaves like an anonymous CV for next::method
        // (mro/next_edgecases.t without Sub::Name).
        boolean anonGlobInstall =
                !newCode.explicitlyRenamed
                        && (anonLike
                                || (coderefFqMatchesGlob(newCode, globName) && !newCode.isDeclared));
        // A bodyless lexical sub is normally private to its pad.  Once its
        // coderef is installed in a named glob it also becomes a method-table
        // stub: retain the slot that exposed it so an inherited call can use
        // that package and method name for AUTOLOAD.  This is semantic state,
        // not a convention based on the compiler's generated lexical name.
        if (anonGlobInstall || newCode.lexicalForwardGlobPlaceholder) {
            int gci = globName.lastIndexOf("::");
            if (gci > 0) {
                newCode.stashInstallPackage = globName.substring(0, gci);
                newCode.stashInstallSub = globName.substring(gci + 2);
            } else {
                newCode.stashInstallPackage = "main";
                newCode.stashInstallSub = globName;
            }
            newCode.installedViaAnonGlobAssign = true;
        } else {
            newCode.stashInstallPackage = null;
            newCode.stashInstallSub = null;
            newCode.installedViaAnonGlobAssign = false;
        }
    }

    /**
     * Perl permits re-exporting the same constant CV without a redefinition
     * warning. Distinct constant subs with equal values are still redefinitions.
     */
    private static boolean isSameCachedConstant(RuntimeCode oldCode, RuntimeCode newCode) {
        boolean sameUnderlyingCode = oldCode == newCode
                || oldCode.codeObject != null && oldCode.codeObject == newCode.codeObject
                || oldCode.subroutine != null && oldCode.subroutine == newCode.subroutine
                || oldCode.__SUB__ != null && oldCode.__SUB__ == newCode.__SUB__;
        if (sameUnderlyingCode) return true;
        boolean constantSub = oldCode.isConstantCv || newCode.isConstantCv
                || oldCode.attributes != null && oldCode.attributes.contains("const")
                || newCode.attributes != null && newCode.attributes.contains("const");
        if (constantSub || oldCode.constantValue == null || newCode.constantValue == null
                || oldCode.constantValue.size() != newCode.constantValue.size()) {
            return false;
        }
        for (int i = 0; i < oldCode.constantValue.size(); i++) {
            RuntimeBase oldValue = oldCode.constantValue.elements.get(i);
            RuntimeBase newValue = newCode.constantValue.elements.get(i);
            if (oldValue == newValue) continue;
            if (!(oldValue instanceof RuntimeScalar oldScalar)
                    || !(newValue instanceof RuntimeScalar newScalar)
                    || oldScalar.type != newScalar.type) {
                return false;
            }
            if (RuntimeScalarType.isReference(oldScalar)) {
                if (oldScalar.value != newScalar.value) return false;
            } else if (!oldScalar.toString().equals(newScalar.toString())) {
                return false;
            }
        }
        return true;
    }

    /** True for a method supplied by a Java-backed PerlModuleBase module. */
    private static boolean isNativeModuleMethod(RuntimeCode code) {
        return code.methodHandle != null
                && code.codeObject instanceof org.perlonjava.runtime.perlmodule.PerlModuleBase;
    }

    /**
     * A named CV is entered in the stash while its source is parsed.  The JVM
     * backend later materializes that declaration through the generated
     * compilation-unit wrapper (which has no subName).  Replacing the parser's
     * CV with that same-file wrapper is definition installation, not a runtime
     * redefinition.
     */
    private static boolean isCompiledDeclarationInstall(RuntimeCode oldCode, RuntimeCode newCode) {
        return oldCode.isDeclared
                && oldCode.cvStartFile != null
                && oldCode.cvStartFile.equals(newCode.cvStartFile)
                && newCode.subName == null
                && newCode.deparseSourceText != null;
    }

    /** Install an existing CODE scalar as a typeglob-copy alias. */
    public static void aliasCodeSlot(String globName, RuntimeScalar sourceCodeRef) {
        if (globName == null || sourceCodeRef == null
                || sourceCodeRef.type != CODE
                || !(sourceCodeRef.value instanceof RuntimeCode newCode)) {
            throw new IllegalArgumentException("A named CODE reference is required");
        }
        RuntimeScalar oldCodeRef = GlobalVariable.globalCodeRefs.get(globName);
        if (oldCodeRef == sourceCodeRef && !WeakRefRegistry.isweak(sourceCodeRef)) {
            return;
        }
        GlobalVariable.globalCodeRefs.put(globName, sourceCodeRef);
        GlobalVariable.replacePinnedCodeRef(
                globName, GlobalVariable.globalCodeRefs.get(globName));
        newCode.hadStashRef = true;
        GlobalVariable.isSubs.put(globName, true);
        InheritanceResolver.invalidateCache();
        int lastColonIdx = globName.lastIndexOf("::");
        if (lastColonIdx > 0) {
            org.perlonjava.runtime.perlmodule.Mro.incrementPackageGeneration(
                    globName.substring(0, lastColonIdx));
        }
    }

    protected static boolean fillForwardCodeRefInPlace(String globName, RuntimeScalar codeContainer, RuntimeScalar value) {
        if (codeContainer == null
                || codeContainer.type != CODE
                || !(codeContainer.value instanceof RuntimeCode existingCode)
                || existingCode.defined()
                || (!(existingCode.isDeclared && existingCode.isSymbolicReference)
                    && !existingCode.hasForwardGlobAlias)
                || value == null
                || value.type != CODE
                || !(value.value instanceof RuntimeCode newCode)
                || !newCode.defined()) {
            return false;
        }
        if (newCode.compilerSupplier != null
                && newCode.constantValue == null
                && newCode.subroutine == null
                && newCode.methodHandle == null
                && newCode.codeObject == null) {
            return false;
        }
        boolean newCodeHasStableName = newCode.packageName != null
                && newCode.subName != null
                && !newCode.subName.isEmpty()
                && !"__ANON__".equals(newCode.subName);
        if (newCodeHasStableName && !coderefFqMatchesGlob(newCode, globName)) {
            return false;
        }

        List<RuntimeCode> forwardAliases = existingCode.forwardGlobAliases;
        existingCode.adoptDefinitionFrom(newCode);
        for (RuntimeCode alias : forwardAliases) {
            if (alias != existingCode) {
                alias.adoptDefinitionFrom(newCode);
            }
        }
        attachCoderefToNamedGlob(existingCode, globName);
        existingCode.hadStashRef = true;
        return true;
    }

    /**
     * Overload without code parameter for backward compatibility.
     */
    public static RuntimeGlob createDetachedWithSlots(
            RuntimeScalar scalar, RuntimeArray array, RuntimeHash hash, RuntimeGlob io) {
        return createDetachedWithSlots(scalar, array, hash, io, null);
    }

    /**
     * Returns a hash code based on the glob name.
     * This ensures that all copies of the same glob (including detached copies)
     * have the same hash code, which is necessary for correct stringification
     * and equality comparisons in Perl code like `$_[0] eq \*FOO`.
     * Anonymous globs (null name) use identity hash for uniqueness.
     *
     * @return Hash code based on the glob name, or identity hash for anonymous globs
     */
    @Override
    public int hashCode() {
        return globName != null ? globName.hashCode() : System.identityHashCode(this);
    }

    /**
     * Checks equality based on glob name.
     * Two RuntimeGlob objects are equal if they have the same globName.
     * This ensures that detached copies compare equal to the original glob.
     * Anonymous globs (null name) use identity equality only.
     *
     * @param obj The object to compare
     * @return true if both are RuntimeGlob with the same globName
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof RuntimeGlob other)) return false;
        return globName != null && globName.equals(other.globName);
    }

    public static boolean isGlobAssigned(String globName) {
        return GlobalVariable.globalGlobs.getOrDefault(globName, false);
    }

    /**
     * Checks if this glob has any defined content in any slot.
     * Used for `defined *glob` which returns true if any slot (scalar, array, hash, code, io, format) is initialized.
     * Note: For arrays/hashes, existence of the slot = defined (even if empty).
     *
     * @return RuntimeScalar true if any slot has content, false otherwise.
     */
    public RuntimeScalar defined() {
        // Check if the glob has been assigned (any slot has content)
        if (GlobalVariable.globalGlobs.getOrDefault(this.globName, false)) {
            return RuntimeScalarCache.scalarTrue;
        }
        // Check scalar slot - must have defined value
        if (GlobalVariable.scalarSlots().containsKey(this.globName)) {
            RuntimeScalar scalar = GlobalVariable.scalarSlots().get(this.globName);
            if (scalar != null && scalar.getDefinedBoolean()) {
                return RuntimeScalarCache.scalarTrue;
            }
        }
        // Check array slot - exists = defined (even if empty)
        if (GlobalVariable.globalArrays.containsKey(this.globName)) {
            return RuntimeScalarCache.scalarTrue;
        }
        // Check hash slot - exists = defined (even if empty)
        if (GlobalVariable.globalHashes.containsKey(this.globName)) {
            return RuntimeScalarCache.scalarTrue;
        }
        // Check code slot - must have defined value
        if (GlobalVariable.globalCodeRefs.containsKey(this.globName)) {
            RuntimeScalar code = GlobalVariable.globalCodeRefs.get(this.globName);
            if (code != null && code.getDefinedBoolean()) {
                return RuntimeScalarCache.scalarTrue;
            }
        }
        // Check IO slot
        if (this.IO != null && this.IO.getDefinedBoolean()) {
            return RuntimeScalarCache.scalarTrue;
        }
        return RuntimeScalarCache.scalarFalse;
    }

    /**
     * Sets the value of the typeglob based on the type of the provided RuntimeScalar.
     * Supports setting CODE and GLOB types, with special handling for IO objects.
     *
     * @param value The RuntimeScalar value to set.
     * @return The set RuntimeScalar value.
     * @throws IllegalStateException if the typeglob assignment is not implemented for the given type.
     */
    public RuntimeScalar set(RuntimeScalar value) {
        if (symbolGensym && value.type == HASHREFERENCE && value.value instanceof RuntimeHash hash
                && RuntimeScalarType.blessedId(value) == 0) {
            // Gensym owns its slots after its stash entry has been deleted.
            // Assign the hash to that glob rather than reintroducing a global slot.
            this.hashSlot = hash;
            return value;
        }
        boolean generatedArraySlot = symbolGensym && value.type == ARRAYREFERENCE;
        boolean generatedScalarAlias = symbolGensym && value.type == REFERENCE;
        if (!generatedArraySlot && !generatedScalarAlias) markGlobAsAssigned();

        switch (value.type) {
            case TIED_SCALAR:
                return set(value.tiedFetch());
            case READONLY_SCALAR:
                return set((RuntimeScalar) value.value);
            case CODE:
                String codeSlotName = GlobalVariable.resolveGlobAlias(this.globName);
                RuntimeScalar currentCodeSlot = GlobalVariable.globalCodeRefs.get(codeSlotName);
                // Assigning the glob's own CV back (`use subs`) is a
                // declaration; only a different CV makes the name assumed.
                if (currentCodeSlot == null || currentCodeSlot.value != value.value) {
                    GlobalVariable.markAssumedCodeGlob(this.globName);
                }
                boolean writesThroughGlobAlias = !codeSlotName.equals(this.globName);
                // A target that already has any non-IO slot is a full GV.
                // Exporting a proxy constant into it replaces only CODE; it
                // must not turn the stash hash view back into a scalar proxy.
                boolean destinationAlreadyPromoted =
                        GlobalVariable.globalCodeRefs.containsKey(codeSlotName)
                                || GlobalVariable.scalarSlots().containsKey(codeSlotName)
                                || GlobalVariable.globalArrays.containsKey(codeSlotName)
                                || GlobalVariable.globalHashes.containsKey(codeSlotName)
                                || GlobalVariable.globalFormatRefs.containsKey(codeSlotName);
                // Exporting a proxy constant through a typeglob keeps the
                // destination's stash entry as the same SCALAR reference,
                // while its CODE slot remains callable.  This is how
                // `*dest = \&source` differs from defining an ordinary sub.
                if (value.value instanceof RuntimeCode sourceCode) {
                    String sourcePseudoName = sourceCode.referenceOriginFqn;
                    if (sourcePseudoName == null) {
                        // A symbolic \&name can reuse the installed constant
                        // CV directly.  That shared CV has no per-reference
                        // origin, but its constant value still identifies the
                        // pseudo-constant stash entry.
                        sourcePseudoName = GlobalVariable.findPseudoConstantCodeRefName(sourceCode);
                    }
                    RuntimeScalar sourcePseudo = sourcePseudoName == null ? null
                            : GlobalVariable.getGlobalPseudoConstant(sourcePseudoName);
                    if (sourcePseudo != null && !destinationAlreadyPromoted) {
                        boolean previouslyExported =
                                GlobalVariable.isPseudoConstantExported(sourcePseudoName, sourcePseudo);
                        if (previouslyExported) {
                            // A second glob export of the same compact CV
                            // forces the source and destination into full GVs
                            // (gv.t's dangling-CV case).
                            GlobalVariable.clearGlobalPseudoConstant(sourcePseudoName);
                            GlobalVariable.clearGlobalPseudoConstant(codeSlotName);
                            sourceCode.isDeclared = true;
                            GlobalVariable.defineGlobalCodeRef(sourcePseudoName).set(value);
                            // The receiving slot is part of the same second
                            // export operation.  Materialize it too: leaving
                            // it as a compact proxy makes \$::{dest} report
                            // REF rather than Perl's full GLOB identity.
                            GlobalVariable.defineGlobalCodeRef(codeSlotName).set(value);
                        } else {
                            GlobalVariable.setGlobalPseudoConstant(this.globName, sourcePseudo);
                        }
                    }
                    // constant.pm's existing-symbol fallback installs a
                    // temporary constant::_dummy CV into the destination
                    // glob.  The CV is no longer anonymous once published:
                    // retain the destination name for later undef/call
                    // diagnostics (gv.t's runperl regression).
                    if (sourceCode.referenceOriginFqn == null
                            || ("constant".equals(sourceCode.packageName)
                            && ("__ANON__".equals(sourceCode.subName)
                            || "_dummy".equals(sourceCode.subName)))) {
                        sourceCode.referenceOriginFqn = this.globName;
                    }
                }
                if (value.value instanceof RuntimeCode aliasedCode
                        && !aliasedCode.defined()
                        && !aliasedCode.lexicalForwardGlobPlaceholder) {
                    String sourceName = aliasedCode.referenceOriginFqn;
                    if (sourceName == null
                            && aliasedCode.packageName != null
                            && aliasedCode.subName != null
                            && !aliasedCode.subName.isEmpty()) {
                        sourceName = aliasedCode.packageName + "::" + aliasedCode.subName;
                    }
                    if (sourceName == null || sourceName.equals(this.globName)) {
                        for (var entry : GlobalVariable.globalCodeRefs.entrySet()) {
                            if (!entry.getKey().equals(this.globName)
                                    && entry.getValue() != null
                                    && entry.getValue().value == aliasedCode) {
                                sourceName = entry.getKey();
                                break;
                            }
                        }
                    }
                    if (sourceName != null && !sourceName.equals(this.globName)) {
                        // Bytecode constants retain the parse-time CV across the
                        // interpreter's runtime-global reset. Rebind an undefined
                        // named reference to the live source slot so both glob
                        // names observe the CV body installed later.
                        RuntimeScalar sourceContainer =
                                GlobalVariable.getGlobalCodeRefForFreshLookup(sourceName);
                        if (sourceContainer.value instanceof RuntimeCode sourceCode) {
                            sourceCode.hasForwardGlobAlias = true;
                            // A bytecode named-reference can carry the declared
                            // forward CV captured at compile time. Rebinding it
                            // to the current runtime slot must preserve that
                            // declaration so a copied stub remains stash-visible.
                            if (aliasedCode.isDeclared) {
                                sourceCode.isDeclared = true;
                            }
                            if (aliasedCode.requiresForwardGlobAliasGroup) {
                                sourceCode.requiresForwardGlobAliasGroup = true;
                            }
                            value = sourceContainer;
                        } else {
                            aliasedCode.hasForwardGlobAlias = true;
                        }
                    }
                }
                // Get or create the code ref container
                RuntimeScalar codeContainer = GlobalVariable.defineGlobalCodeRef(codeSlotName);
                boolean updateWholeGlobAliasGroup = writesThroughGlobAlias
                        || (!isLocalizedGlob(this.globName)
                        && GlobalVariable.isInGlobAliasGroup(this.globName));
                RuntimeCode replacedStashCode = null;

                // A non-local typeglob assignment is a redefinition for
                // prototype purposes too.  Parser-time checks do not see
                // `*name = sub {}`; preserve Perl's mismatch warning when a
                // preceding forward declaration supplied a prototype.
                if (!isLocalizedGlob(this.globName)
                        && codeContainer.value instanceof RuntimeCode oldCode
                        && value.value instanceof RuntimeCode newCode
                        && oldCode != newCode
                        && oldCode.prototype != null
                        && oldCode.isDeclared
                        && !oldCode.defined()
                        && !java.util.Objects.equals(oldCode.prototype, newCode.prototype)) {
                    WarnDie.warnWithCategory(
                            new RuntimeScalar("Prototype mismatch: sub " + this.globName),
                            RuntimeScalarCache.scalarEmptyString,
                            "prototype");
                }

                // A runtime typeglob assignment replaces the CODE slot just as
                // `*name = sub { ... }` does in Perl.  Emit the lexical
                // `redefine` warning before changing the slot; when the warning
                // is fatal the original subroutine must remain installed.  A
                // repeated assignment of the identical coderef is harmless and
                // does not warn on Perl.
                if (codeContainer.value instanceof RuntimeCode oldCode
                        && oldCode.defined()
                        && value.value instanceof RuntimeCode newCode
                        && oldCode != newCode
                        // Native module shims are preloaded before their Perl
                        // facade is compiled.  Installing the facade over that
                        // implementation is initialization, not a user-visible
                        // redefinition (POSIX::LC_* is the core-test case).
                        && !oldCode.isBuiltin
                        && !isNativeModuleMethod(oldCode)
                        && !isCompiledDeclarationInstall(oldCode, newCode)
                        && !isSameCachedConstant(oldCode, newCode)) {
                    String warningPrefix = (oldCode.isConstantCv
                            || oldCode.attributes != null && oldCode.attributes.contains("const"))
                            ? "Constant subroutine " : "Subroutine ";
                    org.perlonjava.runtime.operators.WarnDie.warnWithCategory(
                            new RuntimeScalar(warningPrefix + this.globName + " redefined"),
                            new RuntimeScalar(),
                            "redefine");
                }

                if (value.value instanceof RuntimeCode sourceCode
                        && !sourceCode.defined()
                        && sourceCode.hasForwardGlobAlias
                        && sourceCode.requiresForwardGlobAliasGroup
                        && codeContainer.value instanceof RuntimeCode targetCode
                        && targetCode != sourceCode
                        && !targetCode.defined()) {
                    List<RuntimeCode> aliasGroup = sourceCode.forwardGlobAliases;
                    if (aliasGroup.isEmpty()) {
                        aliasGroup.add(sourceCode);
                    }
                    if (targetCode.forwardGlobAliases != aliasGroup) {
                        for (RuntimeCode alias : targetCode.forwardGlobAliases) {
                            if (!aliasGroup.contains(alias)) {
                                aliasGroup.add(alias);
                            }
                        }
                    }
                    if (!aliasGroup.contains(targetCode)) {
                        aliasGroup.add(targetCode);
                    }
                    for (RuntimeCode alias : aliasGroup) {
                        alias.hasForwardGlobAlias = true;
                        alias.requiresForwardGlobAliasGroup = true;
                        alias.forwardGlobAliases = aliasGroup;
                    }
                    if (sourceCode.lexicalForwardGlobPlaceholder) {
                        sourceCode.lexicalForwardGlobAliasInstalled = true;
                        // The named slot retains its own placeholder CV.  Carry
                        // the lexical-forward provenance onto that receiving CV
                        // so MRO sees the installed slot as the method stub;
                        // its package/sub name remains the glob's real name.
                        targetCode.lexicalForwardGlobPlaceholder = true;
                        targetCode.lexicalForwardGlobAliasInstalled = true;
                        RuntimeGlob.attachCoderefToNamedGlob(targetCode, this.globName);
                        // The lexical storage is not a package CODE slot, so
                        // the normal alias group alone cannot make a later
                        // glob definition visible to direct lexical calls.
                        // Point that storage at the target's live placeholder.
                        value.set(codeContainer);
                    }
                    // Preserve the target's cached placeholder; the shared
                    // alias group will populate it when either name is defined.
                    value = codeContainer;
                }

                if (fillForwardCodeRefInPlace(this.globName, codeContainer, value)) {
                    InheritanceResolver.invalidateCache();
                    GlobalVariable.isSubs.put(this.globName, true);
                    int lastColonIdx = this.globName.lastIndexOf("::");
                    if (lastColonIdx > 0) {
                        String pkgName = this.globName.substring(0, lastColonIdx);
                        org.perlonjava.runtime.perlmodule.Mro.incrementPackageGeneration(pkgName);
                    }
                    return value;
                }

                // Replacing this glob drops only its CODE-slot owner. A saved
                // coderef may still keep the old CV and its optree constants alive;
                // final CV cleanup releases those constants after the last owner leaves.
                if (codeContainer.value instanceof RuntimeCode oldCode) {
                    replacedStashCode = oldCode;
                }

                // A BEGIN-installed `sub () { $lexical }` becomes a constant
                // CV when it enters a glob slot.  Freeze it before parsing
                // continues so later named-sub bodies can inline its value.
                if (value.value instanceof RuntimeCode newCode) {
                    newCode.cacheConstantCvValue();
                }

                codeContainer.set(value);

                // Whole-glob aliases share their CODE slot regardless of
                // which name receives a non-local definition. Localized
                // writes remain temporary and are handled by the save stack.
                if (updateWholeGlobAliasGroup) {
                    for (String alias : GlobalVariable.getGlobAliasGroup(this.globName)) {
                        GlobalVariable.globalCodeRefs.put(alias, codeContainer);
                        GlobalVariable.replacePinnedCodeRef(alias, codeContainer);
                    }
                }

                if (value.value instanceof RuntimeCode newCode) {
                    // Record stash slot FQN for method dispatch helpers without
                    // mutating packageName/subName (caller/Sub::Util::subname and
                    // next::method must keep treating a bare *Pkg::name = sub{}
                    // install as anonymous).
                    RuntimeGlob.attachCoderefToNamedGlob(newCode, this.globName);
                    newCode.hadStashRef = true;
                }
                if (replacedStashCode != null) {
                    replacedStashCode.noteStashOwnerReleased();
                }

                // Invalidate the method resolution cache
                InheritanceResolver.invalidateCache();

                // Mark as an imported override for overridable built-in operators.
                // In Perl 5, typeglob CODE assignment (e.g., *time = \&Time::HiRes::time
                // from Exporter imports) sets the GvIMPORTED_CV flag, which allows the
                // imported sub to override the built-in keyword. Simply defining
                // 'sub close { }' does NOT set this flag. We emulate this by setting
                // isSubs for any CODE typeglob assignment — the parser only checks
                // isSubs for names in the OVERRIDABLE_OP set, so marking non-overridable
                // names has no effect.
                GlobalVariable.isSubs.put(this.globName, true);

                // Increment package generation counter for mro::get_pkg_gen
                int lastColonIdx = this.globName.lastIndexOf("::");
                if (lastColonIdx > 0) {
                    String pkgName = this.globName.substring(0, lastColonIdx);
                    org.perlonjava.runtime.perlmodule.Mro.incrementPackageGeneration(pkgName);
                }

                return value;
            case GLOB, GLOBREFERENCE:
                // *STDOUT = $new_handle
                if (value.value instanceof RuntimeGlob runtimeGlob) {
                    this.set(runtimeGlob);
                } else if (value.value instanceof RuntimeIO runtimeIO) {
                    // *glob = *{$old}{IO} — restore the IO slot
                    this.setIO(runtimeIO);
                }
                return value;
            case ARRAYREFERENCE:
                int arrayBlessId = RuntimeScalarType.blessedId(value);
                if (arrayBlessId != 0
                        && ClassRegistry.isClass(NameNormalizer.getBlessStr(arrayBlessId))) {
                    throw new PerlCompilerException("Can't assign reference to OBJECT into a GLOB");
                }
                // Handle the case where a typeglob is assigned a reference to an array
                // `*foo = \@bar` creates an alias - both names refer to the same array
                // Also update all glob aliases
                if (value.value instanceof RuntimeArray arr) {
                    if (generatedArraySlot) {
                        setGeneratedArraySlot(arr);
                        return value;
                    }
                    GlobalVariable.markPackageGlobalRoot(arr);
                    for (String aliasedName : GlobalVariable.getGlobAliasGroup(this.globName)) {
                        GlobalVariable.globalArrays.put(aliasedName, arr);
                    }
                    // Mark as explicitly declared for strict vars (e.g., Exporter imports)
                    GlobalVariable.declareGlobalArray(this.globName);
                }
                return value;
            case HASHREFERENCE:
                // `*foo = \%bar` creates an alias - both names refer to the same hash
                // Also update all glob aliases
                int hashBlessId = RuntimeScalarType.blessedId(value);
                if (hashBlessId != 0
                        && ClassRegistry.isClass(NameNormalizer.getBlessStr(hashBlessId))) {
                    throw new PerlCompilerException("Can't assign reference to OBJECT into a GLOB");
                }
                if (value.value instanceof RuntimeHash hash) {
                    // `*Clone:: = \%Outer::` is the stash-reference spelling
                    // of a package alias.  Sharing the HASH slot alone is not
                    // enough: descendants such as Clone::Inner must also be
                    // resolved through Outer:: for @ISA and method lookup.
                    if (isStashGlobName(this.globName) && hash instanceof RuntimeStash sourceStash) {
                        if (sourceStash.savedNamespaceMove != null) {
                            sourceStash.installSavedNamespaceMove(this.globName);
                        } else if (GlobalVariable.globalHashes.get(sourceStash.namespace) != sourceStash) {
                            // A saved \%Pkg:: can outlive a rebind of *Pkg::.
                            // Move its old descendants under the new name
                            // instead of resolving through Pkg's replacement.
                            RuntimeGlob moveOwner =
                                    GlobalVariable.detachNamespaceForStaleStash(
                                            sourceStash.namespace, sourceStash);
                            sourceStash.installDetachedNamespaceMove(moveOwner, this.globName);
                        } else {
                            GlobalVariable.setStashAlias(this.globName, sourceStash.namespace);
                        }
                        InheritanceResolver.invalidateCache();
                        GlobalVariable.clearPackageCache();
                    }
                    if ("main::ENV".equals(this.globName) || "ENV".equals(this.globName)) {
                        hash.taintEnvironmentAliasDescription = "another variable";
                    }
                    GlobalVariable.markPackageGlobalRoot(hash);
                    for (String aliasedName : GlobalVariable.getGlobAliasGroup(this.globName)) {
                        GlobalVariable.globalHashes.put(aliasedName, hash);
                    }
                    // Mark as explicitly declared for strict vars (e.g., Exporter imports)
                    GlobalVariable.declareGlobalHash(this.globName);
                }
                return value;
            case REFERENCE:
                // A blessed reference to a glob (for example IO::Scalar's
                // `bless \do { local *FH }`) assigned to a typeglob supplies
                // the glob itself, including its tied IO slot.  It is distinct
                // from `*name = \$scalar`, whose referent is an ordinary
                // scalar cell and must continue to alias only the SCALAR slot.
                if (value.value instanceof RuntimeScalar referent
                        && referent.type == GLOB) {
                    return set(referent.globDeref());
                }
                // `*foo = \$bar` aliases the SCALAR slot to $bar, regardless of what $bar contains.
                // This must replace the scalar container (alias) rather than storing into
                // the existing scalar, otherwise tied scalars would invoke STORE.
                // Note: \@array and \%hash come in as ARRAYREFERENCE/HASHREFERENCE types,
                // not REFERENCE, so they are handled above in their respective cases.
                int blessId = RuntimeScalarType.blessedId(value);
                if (blessId != 0
                        && ClassRegistry.isClass(NameNormalizer.getBlessStr(blessId))) {
                    throw new PerlCompilerException("Can't assign reference to OBJECT into a GLOB");
                }
                if (value.value instanceof RuntimeScalar scalar) {
                    if (symbolGensym) {
                        setGeneratedScalarSlot(scalar);
                        return value;
                    }
                    // Update all glob aliases so that earlier `*A = *B`
                    // (which makes A and B share their SCALAR slot) keeps both
                    // names pointing at the new aliased scalar after `*A = \$x`.
                    for (String aliasedName : GlobalVariable.getGlobAliasGroup(this.globName)) {
                        GlobalVariable.aliasGlobalScalarSlot(aliasedName, scalar);
                    }
                    // Perl imports the slot (for strict vars) only when the assignment comes
                    // from another package, e.g. Exporter's `*{"caller::NAME"} = \$x`.
                    if (assignmentImportsScalar()) {
                        GlobalVariable.declareGlobalVariable(this.globName);
                    }
                }
                return value;
            case UNDEF:
                WarnDie.warnWithCategory(
                        new RuntimeScalar("Undefined value assigned to typeglob"),
                        RuntimeScalarCache.scalarEmptyString,
                        "misc");
                return value;
            case INTEGER:
            case DOUBLE:
            case BOOLEAN:
            case VSTRING:
            case DUALVAR:
                // A bare typeglob passed directly through @_ remains a glob
                // lvalue.  Perl permits it to participate in arithmetic, but
                // rejects replacing that argument with a numeric scalar (for
                // example, `$_[0] += 0`).  Ordinary `*name = 1` assignment
                // continues to replace the glob's scalar slot.
                if (RuntimeCode.isCurrentArgumentAlias(this)) {
                    throw new PerlCompilerException("Can't coerce GLOB to number in numeric context");
                }
                RuntimeIO lastReadline = RuntimeIO.getLastAccessedHandle();
                if (lastReadline != null && this.globName != null
                        && (this.globName.equals(lastReadline.globName)
                            || (this.IO != null && this.IO.value == lastReadline))) {
                    RuntimeIO.setLastAccessedHandle(null);
                }
                // Handle scalar value assignments to typeglobs
                // This replaces the scalar slot of the typeglob.
                // If the current scalar is read-only (e.g., aliased from a for-loop
                // iterating over literal constants), replace it with a new mutable
                // scalar rather than modifying in-place. In Perl 5, *foo = "value"
                // replaces the GvSV slot, not modifies the existing SV in-place.
                RuntimeScalar currentScalar = GlobalVariable.getGlobalVariable(this.globName);
                if (currentScalar instanceof RuntimeScalarReadOnly) {
                    // Includes ReadOnlyAlias (foreach literal-alias):
                    // replace the GvSV slot rather than mutating in place.
                    RuntimeScalar newScalar = new RuntimeScalar();
                    newScalar.set(value);
                    GlobalVariable.aliasGlobalVariable(this.globName, newScalar);
                } else {
                    currentScalar.set(value);
                }
                // Record the dynamic name override for `local *PKG::__ANON__ =
                // 'name'`. We update the *current* glob in globalIORefs (which
                // is the freshly-created glob during a local scope), so readers
                // that look up by name see the override regardless of whether
                // they reached the lvalue before or after `local` swapped the
                // glob. See dev/modules/anon_sub_naming.md.
                if (this.globName != null) {
                    RuntimeGlob currentGlob = GlobalVariable.peekGlobalIO(this.globName);
                    if (currentGlob == null) currentGlob = this;
                    currentGlob.nameOverride = value.toString();
                }
                return value;
            case STRING:
            case BYTE_STRING:
                // A string assigned to a typeglob names another typeglob; it is
                // not a scalar-slot value.  This is the dynamic form of
                // `*foo = *bar` used by modules such as Getopt::EX::Module to
                // borrow a package's DATA handle with
                // `local *data = "$mod\::DATA"`.
                String aliasName = NameNormalizer.normalizeVariableName(
                        value.toString(), RuntimeCode.getCurrentPackage());
                RuntimeStash detachedStash = null;
                if (isStashGlobName(this.globName)) {
                    RuntimeHash oldStash = GlobalVariable.globalHashes.get(this.globName);
                    if (oldStash instanceof RuntimeStash oldRuntimeStash) {
                        detachedStash = oldRuntimeStash;
                        oldRuntimeStash.saveNamespaceMove(
                                GlobalVariable.detachNamespaceForStaleStash(
                                        this.globName, oldRuntimeStash));
                    }
                }
                this.set(GlobalVariable.getGlobalIO(aliasName));
                if (detachedStash != null
                        && GlobalVariable.globalHashes.get(this.globName) != detachedStash) {
                    // The package name no longer supplies a local binding to
                    // the old stash. A saved Perl hash reference may still own
                    // it; that reference's final release will retire the move.
                    detachedStash.localBindingExists = false;
                    MortalList.scopeExitCleanupHash(detachedStash);
                }

                // Perl also uses `local *PKG::__ANON__ = 'name'` to provide a
                // dynamic display name for anonymous subs.  Keep that metadata
                // on the localized destination glob while applying the normal
                // all-slot typeglob alias semantics above.
                if (this.globName != null) {
                    RuntimeGlob currentGlob = GlobalVariable.peekGlobalIO(this.globName);
                    if (currentGlob == null) currentGlob = this;
                    currentGlob.nameOverride = value.toString();
                }
                // LOAD_GLOB may provide a detached snapshot as the lvalue.
                // Once this assignment has rebound the named GV, that
                // temporary snapshot must release its old component slots;
                // a surviving Perl scalar owner keeps them through GLOB_VALUE.
                if (slotSnapshot) releaseDetachedComponentsIfUnowned();
                return value;
            case FORMAT:
                // Handle format assignments to typeglobs
                // Share the same format reference instead of copying content
                if (value.value instanceof RuntimeFormat sourceFormat) {
                    GlobalVariable.setGlobalFormatRef(this.globName, sourceFormat);
                    if (localizedOriginalIO != null) {
                        replaceIOScalar(localizedOriginalIO);
                        RuntimeGlob currentGlob = GlobalVariable.getGlobalIO(this.globName);
                        currentGlob.replaceIOScalar(localizedOriginalIO);
                    }
                }
                return value;
        }
        throw new IllegalStateException("typeglob assignment not implemented for " + value.type);
    }

    /** Return the value produced by Perl's scalar typeglob assignment. */
    public static RuntimeScalar scalarAssignmentResult(RuntimeGlob glob, RuntimeScalar value) {
        RuntimeScalar assigned = glob.set(value);
        return value.type == RuntimeScalarType.CODE ? glob : assigned;
    }

    /**
     * Perl imports a glob's scalar slot (for strict vars) when the assignment comes from a
     * package other than the glob's own. The running package is the active sub's package,
     * or main at file scope.
     */
    private boolean assignmentImportsScalar() {
        String current = RuntimeCode.getActivePackageName();
        if (current == null || current.isEmpty()) current = "main";
        int sep = this.globName == null ? -1 : this.globName.lastIndexOf("::");
        String globPackage = sep > 0 ? this.globName.substring(0, sep) : "main";
        return !globPackage.equals(current);
    }

    /**
     * Sets the current RuntimeScalar object to the values associated with the given RuntimeGlob.
     * This method effectively implements the behavior of assigning one typeglob to another,
     * similar to Perl's typeglob assignment.
     * In Perl, *aaa = *bbb creates ALIASES, not copies. After this assignment:
     * - @aaa and @bbb are THE SAME array (share storage)
     * - %aaa and %bbb are THE SAME hash (share storage)
     * - $aaa and $bbb are THE SAME scalar (share storage)
     *
     * @param value The RuntimeGlob object whose associated values are to be assigned.
     * @return The scalar value associated with the provided RuntimeGlob.
     */
    public RuntimeScalar set(RuntimeGlob value) {
        markGlobAsAssigned();

        // A saved IO alias must remain attached to its old handle if this
        // glob is rebound to a tied handle. Detach only for that IO-changing
        // assignment; format-only glob localization also uses this method's
        // surrounding save/restore machinery but must keep its IO metadata.
        if (value.IO != null
                && (value.IO.type == TIED_SCALAR || value.IO.value instanceof TieHandle)) {
            RuntimeScalar displacedIO = localizedOriginalIO != null ? localizedOriginalIO : this.IO;
            if (displacedIO != null && displacedIO.value instanceof RuntimeIO runtimeIO) {
                runtimeIO.globName = null;
            }
        }

        // Anonymous globs (from "open my $fh, ...") have no global name.
        // Just copy the IO slot — no aliasing needed.
        // This matches Perl 5: *STDOUT = $lexical_fh only replaces the IO slot.
        if (value.globName == null) {
            // Save old IO for selectedHandle check (needed for local *STDOUT = $fh)
            RuntimeIO oldRuntimeIO = null;
            if (this.IO != null && this.IO.value instanceof RuntimeIO rio) {
                oldRuntimeIO = rio;
            }

            replaceIOScalar(value.IO);
            this.retainedIoGlob = value;
            // Also update the global IO entry for this glob
            if (this.globName != null) {
                RuntimeGlob targetIO = GlobalVariable.getGlobalIO(this.globName);
                targetIO.replaceIOScalar(value.IO);
            }

            // Update selectedHandle if the old IO was the currently selected output handle.
            // This ensures that `local *STDOUT = $fh` redirects bare `print` (no filehandle)
            // to the new handle, not just explicit `print STDOUT`.
            if (oldRuntimeIO != null && oldRuntimeIO == RuntimeIO.getSelectedHandle()
                    && value.IO != null && value.IO.value instanceof RuntimeIO newRIO) {
                RuntimeIO.setSelectedHandle(newRIO);
            }

            return value.scalar();
        }

        // `*dst = *src` leaves *dst{NAME} and *dst{PACKAGE} attached to dst,
        // but the scalar glob value stringifies as the source GV. Preserve an
        // already-propagated source identity through chains of assignments.
        String sourceStringificationName = value.stringificationName != null
                ? value.stringificationName : value.globName;
        this.stringificationName = sourceStringificationName;
        // Some compiler paths obtain a lightweight glob wrapper for the
        // lvalue while scalar reads later reach the canonical IO entry. Keep
        // both views' GV identity synchronized.
        RuntimeGlob canonicalTarget = GlobalVariable.peekGlobalIO(this.globName);
        if (canonicalTarget != null) {
            canonicalTarget.stringificationName = sourceStringificationName;
        }

        if (isStashGlobName(this.globName) && isStashGlobName(value.globName)) {
            if (value.namespaceMove != null) {
                GlobalVariable.installNamespaceMove(value.namespaceMove, this.globName);
            } else {
                GlobalVariable.setStashAlias(this.globName, value.globName);
            }
            // Unify the stash-view hash so `\%Dst:: == \%Src::` and `*Dst::{HASH} == *Src::{HASH}`.
            // Without this, the two RuntimeStash objects remain distinct even though name-level
            // lookups resolve through stashAliases. Perl 5 semantics make the two package hashes
            // share the same underlying SV.
            RuntimeHash srcStash = GlobalVariable.getGlobalHash(value.globName);
            GlobalVariable.markPackageGlobalRoot(srcStash);
            GlobalVariable.globalHashes.put(this.globName, srcStash);
            // Migrate any pre-existing IO entries from Dst:: to Src::. Unlike code
            // and variable slots (where real Perl keeps the CV/SV pinned to its
            // compile-time package), IO handles are usually transient and the
            // parser's DATA filehandle placeholder is the common case that
            // NEEDS to follow the alias — otherwise `<DATA>` in the aliased
            // package reads an empty handle because the placeholder was set up
            // at Dst::DATA before this alias declaration ran.
            GlobalVariable.migrateStashIOEntries(this.globName, value.globName);
            InheritanceResolver.invalidateCache();
            GlobalVariable.clearPackageCache();
            return value.scalar();
        }

        // Keep the slot alias relationship during `local *name = *other` too:
        // later assignments through the localized glob (for example,
        // `*SYM = \$value`) must reach the source GV's slots. dynamicSaveState
        // preserves the outer GV identity and dynamicRestoreState restores the
        // prior name relationship when this localized scope ends.
        GlobalVariable.setGlobAlias(this.globName, value.globName);

        // Retrieve the RuntimeScalar value associated with the provided RuntimeGlob.
        RuntimeScalar result = value.scalar();

        // Retrieve the name of the glob from the provided RuntimeGlob object.
        String globName = value.globName;

        // Create ALIASES by making both names point to the same objects in the global maps
        // This is the key difference from the old implementation which created references

        // Alias the CODE slot: Update the existing RuntimeScalar's value instead of replacing it.
        // This is critical because compiled code may have cached references to the existing
        // RuntimeScalar at compile time. Replacing the map entry would leave cached references
        // pointing to the old (now orphaned) RuntimeScalar, causing calls to fail after
        // the stash entry is deleted.
        RuntimeScalar sourceCode = value.slotSnapshot
                ? value.codeSlot
                : GlobalVariable.getGlobalCodeRef(globName);
        if (sourceCode == null) {
            sourceCode = new RuntimeScalar();
        }
        RuntimeScalar targetCode = GlobalVariable.getGlobalCodeRef(this.globName);
        targetCode.set(sourceCode);  // Copy value into existing RuntimeScalar
        // Invalidate the method resolution cache
        InheritanceResolver.invalidateCache();

        // Alias the IO slot: both names point to the same IO object
        // Must update BOTH this.IO (for detached copies) AND the global glob's IO
        //
        // NOTE: Prefer `value.IO` (the RuntimeGlob instance that was actually
        // passed in) over `getGlobalIO(globName).IO`.  The two may differ when
        // the source glob has been removed from its stash, which is exactly
        // what `Symbol::gensym` does (it creates `*Symbol::GEN<n>`, stashes a
        // reference, and then `delete $Symbol::{GEN<n>}` to make the glob
        // "anonymous").  A subsequent `tie *$ref, ...` stores the TieHandle
        // on that original RuntimeGlob — not in any stash — so
        // `getGlobalIO(globName)` would materialise a *fresh* empty glob and
        // the tie would be lost during `*STDERR = $fh` / `*STDERR = *$fh`.
        RuntimeGlob sourceIO = GlobalVariable.getGlobalIO(globName);
        RuntimeGlob targetIO = GlobalVariable.getGlobalIO(this.globName);

        // Prefer the source glob's IO scalar so that writes during the local
        // scope are visible to the caller after it exits. This matches Perl 5
        // semantics for `local(*F) = @_` where `*F` from the caller and the
        // local scope's `*F` need to share the same IO slot.
        //
        // The exception is `RuntimeStashEntry`: stash lookups like
        // `$Pkg::{FH}` return a fresh per-call clone whose IO scalar is an
        // orphaned empty placeholder, never connected to the canonical glob
        // in globalIORefs. Aliasing to that orphaned scalar would make
        // `open()` modify a scalar nobody else can see. For stash entries we
        // therefore fall back to `sourceIO.IO` (the canonical glob's IO).
        RuntimeScalar ioSource;
        if (value instanceof RuntimeStashEntry) {
            // Use canonical IO unless the stash entry itself happens to
            // already carry a real RuntimeIO (Symbol::gensym pattern, where
            // the entry was tied or had its slot populated directly).
            if (value.IO != null
                    && (value.IO.value instanceof RuntimeIO
                            || value.IO.type == RuntimeScalarType.TIED_SCALAR)) {
                ioSource = value.IO;
            } else {
                ioSource = sourceIO.IO;
            }
        } else {
            ioSource = (value.IO != null) ? value.IO : sourceIO.IO;
        }

        // Save old IO for selectedHandle check (needed for local *STDOUT = *OTHER)
        RuntimeIO oldRuntimeIO = null;
        if (this.IO != null && this.IO.value instanceof RuntimeIO rio) {
            oldRuntimeIO = rio;
        }

        if (!isLocalizedGlob(this.globName)) {
            replaceIOScalar(ioSource);
        }
        targetIO.replaceIOScalar(ioSource);

        // Update selectedHandle if the old IO was the currently selected output handle
        if (oldRuntimeIO != null && oldRuntimeIO == RuntimeIO.getSelectedHandle()
                && ioSource != null && ioSource.value instanceof RuntimeIO newRIO) {
            RuntimeIO.setSelectedHandle(newRIO);
        }

        // Alias the ARRAY slot: both names point to the same RuntimeArray object.
        // Only alias if the source actually has an array slot — calling
        // getGlobalArray() here would auto-vivify an empty array, which then
        // makes `defined *dst{ARRAY}` return true even though neither source
        // nor dest ever had an array. Devel::Symdump and other introspection
        // modules rely on the absence of these slots.
        // @ISA is special: `*Fooo::ISA = *Baro::ISA` must make a later
        // `@Fooo::ISA = (...)` visible through Baro even when neither side
        // had an ARRAY slot at alias time.  Ordinary absent ARRAY slots stay
        // unmaterialized so `defined *glob{ARRAY}` retains its Perl meaning.
        if (((value.slotSnapshot || value.symbolGensym) && value.arraySlot != null)
                || GlobalVariable.existsGlobalArray(globName)
                || this.globName.endsWith("::ISA")
                || globName.endsWith("::ISA")) {
            RuntimeArray sourceArray;
            if (value.slotSnapshot || value.symbolGensym) {
                sourceArray = value.arraySlot;
            } else if (this.globName.endsWith("::ISA") || globName.endsWith("::ISA")) {
                // Read the source slot directly.  Alias-group lookup here can
                // see Target's old @ISA after `*Target::ISA = *Empty` and
                // incorrectly retain its inherited classes.
                sourceArray = GlobalVariable.globalArrays.get(globName);
                if (sourceArray == null) {
                    sourceArray = GlobalVariable.markPackageGlobalRoot(new RuntimeArray());
                    sourceArray.markIsaArray();
                    GlobalVariable.globalArrays.put(globName, sourceArray);
                }
            } else {
                sourceArray = GlobalVariable.getGlobalArray(globName);
            }
            if (sourceArray == null) {
                sourceArray = GlobalVariable.markPackageGlobalRoot(new RuntimeArray());
                sourceArray.markIsaArray();
                GlobalVariable.globalArrays.put(globName, sourceArray);
            }
            // Parser-time references to @ISA keep the destination array
            // object.  Retargeting only the map entry during `*Fooo::ISA =
            // *Baro::ISA` leaves a later `@Fooo::ISA = ...` writing that old
            // object while method lookup reads Baro's replacement.  Preserve
            // the already-visible destination container and make the source
            // name share it instead.
            RuntimeArray destinationArray = GlobalVariable.globalArrays.get(this.globName);
            if (destinationArray != null
                    && this.globName.endsWith("::ISA")
                    && globName.endsWith("::ISA")
                    && destinationArray.size() == 0) {
                sourceArray = destinationArray;
                GlobalVariable.globalArrays.put(globName, sourceArray);
            }
            GlobalVariable.markPackageGlobalRoot(sourceArray);
            sourceArray.markIsaArray();
            GlobalVariable.globalArrays.put(this.globName, sourceArray);
        }

        // Alias the HASH slot: both names point to the same RuntimeHash object.
        // Stash globs (name ends with "::") always have an intrinsic HASH slot
        // that mirrors the package's symbol table — getGlobSlot("HASH") returns
        // it unconditionally for stashes, so we must materialise the alias here
        // even if globalHashes hasn't been populated yet.
        boolean sourceHasHash = ((value.slotSnapshot || value.symbolGensym) && value.hashSlot != null)
                || GlobalVariable.existsGlobalHash(globName)
                || isStashGlobName(globName)
                || (!isLocalizedGlob(this.globName)
                    && (globName.equals("main::!")
                        || globName.equals("main::+")
                        || globName.equals("main::-")));
        if (sourceHasHash) {
            RuntimeHash sourceHash = value.slotSnapshot || value.symbolGensym
                    ? value.hashSlot
                    : GlobalVariable.getGlobalHash(globName);
            if ("main::ENV".equals(this.globName) || "ENV".equals(this.globName)) {
                String sourceName = globName.startsWith("main::")
                        ? globName.substring(6) : globName;
                sourceHash.taintEnvironmentAliasDescription = "%" + sourceName;
            }
            GlobalVariable.markPackageGlobalRoot(sourceHash);
            GlobalVariable.globalHashes.put(this.globName, sourceHash);
        }

        // Alias the SCALAR slot: both names point to the same RuntimeScalar
        // object. We deliberately auto-vivify the source side when it doesn't
        // exist yet — unlike arrays/hashes, a scalar slot is always present
        // in real Perl semantics (a glob's GvSV is conceptually always there,
        // even if it holds undef), so consumers like `*& = *a6; *& = 0`
        // expect that `*& = *a6` makes `*&` and `*a6` share storage even when
        // neither has been written yet. Without this, the second `*& = 0`
        // hits the original read-only `$&` instead of the freshly-aliased
        // scalar (refstack.t GH#15752).
        RuntimeScalar sourceScalar = value.slotSnapshot || value.symbolGensym
                ? value.getGlobScalarSlot()
                : GlobalVariable.getGlobalVariable(globName);
        GlobalVariable.markPackageGlobalRoot(sourceScalar);
        GlobalVariable.scalarSlots().put(this.globName, sourceScalar);
        // A whole-glob import from another package makes the slot visible to strict vars
        // (e.g. Exporter's *CWD).
        if (assignmentImportsScalar()) {
            GlobalVariable.declareGlobalVariable(this.globName);
        }

        // Alias the FORMAT slot: both names point to the same RuntimeFormat object
        RuntimeFormat sourceFormat = GlobalVariable.getGlobalFormatRef(globName);
        // A FORMAT slot is aliasable before its format body is defined. A
        // later `format B = ...` must therefore become visible through an
        // earlier `*A = *B{FORMAT}` alias.
        GlobalVariable.setGlobalFormatRef(this.globName, sourceFormat);

        // Return the scalar value associated with the provided RuntimeGlob.
        return value.scalar();
    }

    private void markGlobAsAssigned() {
        GlobalVariable.markStashEntryVisible(globName);
        GlobalVariable.clearGlobalPseudoConstant(globName);
        GlobalVariable.markExplicitGlobAssignment(globName);
        // Mark this name as having been assigned via glob syntax (e.g. *CORE::GLOBAL::do = ...)
        // This distinction is crucial because subroutines assigned via glob assignment
        // are eligible to override built-in operators, whereas those defined using
        // 'sub CORE::GLOBAL::do { ... }' are not, unless a glob was assigned first.
        //
        // PerlOnJava does not use real Perl globs (Gv structures), so this global
        // hash acts as a minimal tracking mechanism to emulate Perl's override behavior.
        //
        // Later, during compilation of built-in operators (like 'do EXPR'), we can consult
        // this map to determine whether to check for an override in CORE::GLOBAL.
        GlobalVariable.globalGlobs.put(globName, true);
    }

    /**
     * Get a typeglob slot (CODE, SCALAR, ARRAY, HASH, IO, FORMAT).
     * This implements the *glob{SLOT} syntax for accessing glob slots by name.
     * Note: This is NOT the same as *glob->{Key} which accesses the glob's hash slot.
     * The two operations are distinguished at the compiler level.
     *
     * @param index The scalar representing the slot name to access.
     * @return A RuntimeScalar representing the slot value or reference. If the slot name
     * is not recognized, an empty RuntimeScalar is returned.
     */
    public RuntimeScalar getGlobSlot(RuntimeScalar index) {
        return switch (index.toString()) {
            case "CODE" -> {
                // For detached globs (null globName, from stash delete), use local code slot.
                // Named glob snapshots copied into scalars should still report CODE from
                // the visible stash only; otherwise saved glob values keep methods alive
                // after namespace::clean/autoclean removes them from the package.
                if (this.globName == null) {
                    if (this.codeSlot == null) yield new RuntimeScalar();
                    yield new RuntimeScalar(this.codeSlot);
                }
                // Only return CODE ref if it's in the stash (globalCodeRefs).
                // We must NOT use getGlobalCodeRef() here because it returns pinned
                // references that survive stash deletion. When checking *{glob}{CODE},
                // we want to see if the sub is actually in the stash, not if it was
                // ever defined and pinned. This is critical for Moo's bootstrap
                // mechanism where a sub deletes itself from the stash.
                RuntimeScalar codeRef = GlobalVariable.globalCodeRefs.get(this.globName);
                if (codeRef != null && codeRef.type == RuntimeScalarType.CODE && codeRef.value instanceof RuntimeCode code) {
                    if (code.defined() || code.isDeclared) {
                        // *glob{CODE} returns the CV value, not its mutable
                        // stash slot. Localizing the glob can replace that
                        // slot while a saved code reference must keep the
                        // original CV.
                        yield new RuntimeScalar(codeRef);
                    }
                }
                yield new RuntimeScalar(); // Return undef if code doesn't exist
            }
            case "PACKAGE" -> {
                // Return the package that owns this glob.
                if (this.globName == null) yield new RuntimeScalar();
                int lastColonIndex = this.globName.lastIndexOf("::");
                String pkg = lastColonIndex >= 0 ? this.globName.substring(0, lastColonIndex) : "main";
                yield new RuntimeScalar(NameNormalizer.getBlessStrForClassName(pkg));
            }
            case "NAME" -> {
                // Return the name of this glob (without the package prefix)
                if (this.globName == null) yield new RuntimeScalar();
                // A stash glob names the package itself, so its NAME slot
                // retains the trailing separator (e.g. *Config::{NAME} is
                // the string "Config::", not the empty string).
                if (this.globName.endsWith("::")) yield new RuntimeScalar(this.globName);
                int lastColonIndex = this.globName.lastIndexOf("::");
                String name = lastColonIndex >= 0 ? this.globName.substring(lastColonIndex + 2) : this.globName;
                yield new RuntimeScalar(name);
            }
            case "IO", "FILEHANDLE" -> {
                // Accessing the IO slot yields a blessable reference-like value.
                // We model this by returning a GLOBREFERENCE wrapper around the RuntimeIO.
                //
                // For named globs we may be looking at a *copy* of the canonical
                // glob (e.g. RuntimeStashEntry, or the lightweight clone produced
                // by globDeref()). `open(Pkg::FH, ...)` only stores the
                // RuntimeIO on the canonical glob in globalIORefs, so consult
                // that as a fallback when the local IO slot is empty.
                RuntimeScalar effectiveIO = this.IO;
                RuntimeGlob ioOwner = this;
                if ((effectiveIO == null || effectiveIO.value == null) && this.globName != null) {
                    RuntimeGlob canonical = GlobalVariable.peekGlobalIO(this.globName);
                    if (canonical != null && canonical != this && canonical.IO != null) {
                        effectiveIO = canonical.IO;
                        ioOwner = canonical;
                    }
                }
                // Only detached glob wrappers need to remember the canonical
                // owner.  A direct *STDOUT{IO}, for example, must still
                // dereference to Perl's anonymous PVIO glob.
                if (ioOwner != this && effectiveIO != null
                        && effectiveIO.value instanceof RuntimeIO runtimeIO) {
                    runtimeIO.setOwnerGlob(ioOwner);
                }
                if (effectiveIO != null && effectiveIO.type == RuntimeScalarType.GLOB
                        && effectiveIO.value instanceof RuntimeIO) {
                    RuntimeScalar ioRef = new RuntimeScalar();
                    ioRef.type = RuntimeScalarType.GLOBREFERENCE;
                    ioRef.value = effectiveIO.value;
                    ioRef.blessId = effectiveIO.blessId;
                    yield ioRef;
                }
                yield effectiveIO != null ? effectiveIO : IO;
            }
            case "SCALAR" -> {
                // For anonymous globs (null globName), use local scalarSlot
                if (this.globName == null || this.slotSnapshot || this.symbolGensym) {
                    if (this.scalarSlot == null) {
                        this.scalarSlot = new RuntimeScalar();
                    }
                    yield this.scalarSlot.createReference();
                }
                yield GlobalVariable.getGlobalVariable(this.globName).createReference();
            }
            case "ARRAY" -> {
                // `*_{ARRAY}` inside a sub is the live @_ array for that
                // invocation, not the package-global @_ slot.  This also
                // preserves the frame-local array through a returned glob
                // slot reference.
                String underscoreGlobName = GlobalVariable.resolveGlobAlias(this.globName);
                if (isUnderscoreGlobName(underscoreGlobName)
                        && !PerlRuntime.current().executionState()
                                .explicitlyUndefinedGlobArraySlots.contains(this.globName)
                        && !PerlRuntime.current().executionState()
                                .explicitlyUndefinedGlobArraySlots.contains(underscoreGlobName)
                        && !isUnderscoreGlobLocalizedForCurrentCall()) {
                    RuntimeArray currentArgs = RuntimeCode.getCurrentArgs();
                    if (currentArgs != null) {
                        yield currentArgs.createReference();
                    }
                }
                // Slot queries do not create storage on anonymous or detached globs.
                if (this.globName == null || this.symbolGensym || this.slotSnapshot) {
                    yield this.arraySlot != null
                            ? this.arraySlot.createReference()
                            : new RuntimeScalar();
                }
                // Only return reference if array exists (has elements or was explicitly created)
                String aggregateName = aggregateLookupName();
                if (GlobalVariable.existsGlobalArray(aggregateName)) {
                    yield GlobalVariable.getGlobalArray(aggregateName).createReference();
                }
                yield new RuntimeScalar(); // Return undef if array doesn't exist
            }
            case "HASH" -> {
                // The private arrow-dereference hash is not this GV's HASH slot.
                if (this.globName == null || this.symbolGensym) {
                    yield this.hashSlot != null
                            ? this.hashSlot.createReference()
                            : new RuntimeScalar();
                }
                String aggregateName = aggregateLookupName();
                if (this.slotSnapshot) {
                    if (this.hashSlotAliasesNamedGlob
                            && !GlobalVariable.existsGlobalHash(aggregateName)) {
                        yield new RuntimeScalar();
                    }
                    if (this.hashSlot == null && this.hashSlotAliasesNamedGlob
                            && GlobalVariable.existsGlobalHash(aggregateName)) {
                        this.hashSlot = GlobalVariable.getGlobalHash(aggregateName);
                    }
                    yield this.hashSlot != null
                            ? this.hashSlot.createReference()
                            : new RuntimeScalar();
                }
                // Stash entries: *Pkg::{HASH} always returns the package's symbol table,
                // even if it hasn't been explicitly materialized. This mirrors Perl 5
                // where the stash is an intrinsic property of the package.
                // getGlobalHash() internally normalizes "main::Foo::" -> "Foo::".
                if (isStashGlobName(this.globName)) {
                    yield GlobalVariable.getGlobalHash(this.globName).createReference();
                }
                // Only return reference if hash exists (has elements or was explicitly created)
                if (GlobalVariable.existsGlobalHash(aggregateName)) {
                    yield GlobalVariable.getGlobalHash(aggregateName).createReference();
                }
                yield new RuntimeScalar(); // Return undef if hash doesn't exist
            }
            case "FORMAT" -> {
                RuntimeFormat format = GlobalVariable.globalFormatRefs.get(this.globName);
                yield format != null && format.isFormatDefined() ? format : new RuntimeScalar();
            }
            case "GLOB" -> {
                // *glob{GLOB} returns a reference to the glob itself (\*glob)
                // LOAD_GLOB may have supplied a detached snapshot for IO
                // lifetime purposes. A named GLOB slot is nevertheless the
                // canonical stash glob, whose identity is observable.
                RuntimeGlob glob = this.globName == null ? this : GlobalVariable.getGlobalIO(this.globName);
                yield glob.createReference();
            }
            default -> new RuntimeScalar();
        };
    }

    /**
     * Get the scalar slot value for scalar dereference of a glob.
     * This is distinct from *glob{SCALAR}, which returns a reference to the slot.
     */
    public RuntimeScalar getGlobScalarSlot() {
        if (this.globName == null || this.slotSnapshot || this.symbolGensym) {
            if (this.scalarSlot == null) {
                this.scalarSlot = new RuntimeScalar();
            }
            return this.scalarSlot;
        }
        return GlobalVariable.getGlobalVariable(this.globName);
    }

    public RuntimeScalar getIO() {
        return this.IO;
    }

    /**
     * Get the hash slot for this glob.
     * Uses private arrow storage on localized globs, then checks detached
     * slots and the named hash table.
     */
    public RuntimeHash getGlobHash() {
        if (this.arrowHashSlot != null) return this.arrowHashSlot;
        if (this.slotSnapshot || this.symbolGensym) {
            if (this.hashSlot == null) {
                this.hashSlot = !this.symbolGensym
                        && this.hashSlotAliasesNamedGlob && this.globName != null
                        ? GlobalVariable.getGlobalHash(aggregateLookupName())
                        : new RuntimeHash();
            }
            return this.hashSlot;
        }
        if (this.hashSlot != null) {
            return this.hashSlot;
        }
        if (this.globName == null) {
            this.hashSlot = new RuntimeHash();
            return this.hashSlot;
        }
        // For stash globs (name ends with ::), resolve to the correct package stash.
        // The glob for $::{"UNIVERSAL::"} has globName "main::UNIVERSAL::" but the
        // stash is stored with key "UNIVERSAL::". Strip "main::" for top-level packages.
        if (isStashGlobName(this.globName)) {
            // Strip a leading "main::" only when there is something after it
            // (e.g. "main::Foo::" -> "Foo::"). For the bare "main::" stash,
            // keep the key intact so we don't end up looking up "" and
            // returning an empty hash. Mirrors GlobalVariable.getGlobalHash().
            String stashKey = this.globName.length() > 6 && this.globName.startsWith("main::")
                    ? this.globName.substring(6)
                    : this.globName;
            return GlobalVariable.getGlobalHash(stashKey);
        }
        return GlobalVariable.getGlobalHash(aggregateLookupName());
    }

    /**
     * Get the array slot for this glob.
     * For anonymous globs (null globName), uses the local arraySlot field.
     * For named globs, retrieves from GlobalVariable.
     */
    public RuntimeArray getGlobArray() {
        if (this.globName == null || this.slotSnapshot || this.symbolGensym) {
            if (this.arraySlot == null) {
                this.arraySlot = new RuntimeArray();
            }
            return this.arraySlot;
        }
        return GlobalVariable.getGlobalArray(aggregateLookupName());
    }

    public RuntimeGlob setIO(RuntimeScalar io) {
        if (symbolGensym || GlobalVariable.isIORefHiddenAfterStashDelete(this.globName)) {
            GlobalVariable.hideIORefAfterStashDelete(this.globName);
        } else {
            GlobalVariable.markStashEntryVisible(this.globName);
        }
        acceptedSocket = false;
        // Check if the current IO is the selected handle - if so, update it
        RuntimeIO oldIO = null;
        if (this.IO.value instanceof RuntimeIO) {
            oldIO = (RuntimeIO) this.IO.value;
        }
        // If IO slot is tied (TIED_SCALAR with TieHandle), replace it entirely
        // Otherwise use set() to modify in place, preserving sharing with detached copies
        if (this.IO.type == RuntimeScalarType.TIED_SCALAR) {
            replaceIOScalar(io);
        } else {
            this.IO.type = io.type;
            this.IO.value = io.value;
        }
        // If the IO scalar contains a RuntimeIO, set its glob name
        if (io.value instanceof RuntimeIO runtimeIO) {
            runtimeIO.globName = this.globName;
            updateStandardRuntimeHandle(runtimeIO);
            // Update selectedHandle if the old IO was the selected handle
            if (oldIO != null && oldIO == RuntimeIO.getSelectedHandle()) {
                RuntimeIO.setSelectedHandle(runtimeIO);
            }
        }
        return this;
    }

    public RuntimeGlob setIO(RuntimeIO io) {
        return setIO(io, true);
    }

    /**
     * Install an IO slot without restoring a glob that Symbol::gensym removed
     * from its stash.  The retained glob must keep its identity: tied handles
     * and other users of the reference still observe that same glob, while the
     * deleted stash entry must not become a permanent owner of its IO.
     */
    public RuntimeGlob setIOKeepingStashHidden(RuntimeIO io) {
        return setIO(io, false);
    }

    private RuntimeGlob setIO(RuntimeIO io, boolean makeStashEntryVisible) {
        if (symbolGensym || !makeStashEntryVisible
                || GlobalVariable.isIORefHiddenAfterStashDelete(this.globName)) {
            GlobalVariable.hideIORefAfterStashDelete(this.globName);
        } else {
            GlobalVariable.markStashEntryVisible(this.globName);
        }
        acceptedSocket = false;
        // Set the glob name in the RuntimeIO for proper stringification
        io.globName = this.globName;
        // Check if the current IO is the selected handle - if so, update it
        RuntimeIO oldIO = null;
        if (this.IO.value instanceof RuntimeIO) {
            oldIO = (RuntimeIO) this.IO.value;
        }
        // If IO slot is tied (TIED_SCALAR with TieHandle), replace it entirely
        // Otherwise modify in place, preserving sharing with detached copies
        if (this.IO.type == RuntimeScalarType.TIED_SCALAR) {
            replaceIOScalar(new RuntimeScalar(io));
        } else {
            this.IO.type = RuntimeScalarType.GLOB;  // RuntimeIO is stored as GLOB type
            this.IO.value = io;
        }
        // Update selectedHandle if the old IO was the selected handle
        // This ensures that when STDOUT is redirected, print without explicit
        // filehandle uses the new handle
        if (oldIO != null && oldIO == RuntimeIO.getSelectedHandle()) {
            RuntimeIO.setSelectedHandle(io);
        }
        updateStandardRuntimeHandle(io);
        return this;
    }

    public RuntimeGlob openIO(RuntimeIO io) {
        // Reopening an anonymous scalar handle reuses its glob identity. Any
        // destruction deferred for the previous IO generation is superseded
        // by the new open handle.
        clearDeferredIoDestruction();
        if (this.IO != null
                && this.IO.type != RuntimeScalarType.TIED_SCALAR
                && this.IO.value instanceof RuntimeIO existingIO
                && existingIO != io) {
            RuntimeIO oldSelected = existingIO == RuntimeIO.getSelectedHandle() ? existingIO : null;
            // Scalar filehandles use anonymous globs. Reopening the same scalar
            // preserves its PVIO identity for aliases, but Perl closes the old
            // open file description before installing the replacement. The
            // standard handles also keep their PVIO while dropping the previous
            // stream. Other named globs keep their existing fork-open path.
            Integer standardFd = standardFdForGlobName(this.globName);
            if ((this.globName == null || standardFd != null)
                    && existingIO.ioHandle != null
                    && existingIO.ioHandle != io.ioHandle
                    && !(existingIO.ioHandle instanceof ClosedIOHandle)) {
                existingIO.close();
            }
            existingIO.replaceStateFrom(io);
            existingIO.globName = this.globName;
            if (standardFd != null) {
                existingIO.moveToStandardDescriptor(standardFd);
            }
            if (oldSelected != null) {
                RuntimeIO.setSelectedHandle(existingIO);
            }
            return this;
        }
        return setIO(io);
    }

    private static Integer standardFdForGlobName(String globName) {
        if ("main::STDIN".equals(globName)) {
            return 0;
        }
        if ("main::STDOUT".equals(globName)) {
            return 1;
        }
        if ("main::STDERR".equals(globName)) {
            return 2;
        }
        return null;
    }

    private void updateStandardRuntimeHandle(RuntimeIO io) {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime != null && runtime.standardIOGlob(globName) != null) {
            runtime.replaceStandardHandle(globName, io);
        }
    }

    /**
     * Counts the number of elements in the typeglob.
     *
     * @return The number of elements, which is always 1 for a typeglob.
     */
    public int countElements() {
        return 1;
    }

    /**
     * Returns a string representation of the typeglob.
     *
     * @return A string in the format "*globName".
     */
    public String toString() {
        return "*" + effectiveStringificationName();
    }

    private String effectiveStringificationName() {
        String name = stringificationName != null ? stringificationName : globName;
        if (name == null) return null;
        if ("main::".equals(name)) return "main::main::";
        int packageSeparator = name.lastIndexOf("::");
        if (packageSeparator <= 0) return name;
        String packageName = name.substring(0, packageSeparator);
        if (GlobalVariable.isAnonymousStashPackage(packageName)) {
            String sourceNamespace = name.substring(0, packageSeparator + 2);
            for (Map.Entry<String, String> alias : GlobalVariable.stashAliases.entrySet()) {
                if (sourceNamespace.equals(alias.getValue())) {
                    return alias.getKey() + name.substring(packageSeparator);
                }
            }
            return "__ANON__" + name.substring(packageSeparator);
        }
        return name;
    }

    /** Set a display-only GV name for a detached lexical or anonymous glob. */
    public RuntimeGlob setStringificationName(String name) {
        this.stringificationName = name;
        return this;
    }

    /**
     * Returns a string representation of the typeglob reference.
     * The format is "GLOB(hashCode)" where hashCode is the unique identifier for this instance.
     *
     * @return A string representation of the typeglob reference.
     */
    public String toStringRef() {
        registerReferenceAddress();
        String ref = "GLOB(0x" + referenceAddressHex() + ")";
        return (blessId == 0
                ? ref
                : NameNormalizer.getBlessDisplayStr(blessId) + "=" + ref);
    }

    /**
     * Returns an integer representation of the typeglob reference.
     * This is the unsigned interpretation of the hash code.
     * Note: This may overflow for hash codes > Integer.MAX_VALUE, but
     * getDoubleRef() returns the correct unsigned value.
     *
     * @return The hash code of this instance as unsigned (may overflow).
     */
    public int getIntRef() {
        return this.hashCode();
    }

    /**
     * Returns a double representation of the typeglob reference.
     * This is the unsigned interpretation of the hash code, matching what
     * hex() would return from the stringified address in toStringRef().
     *
     * @return The hash code as an unsigned value (as double).
     */
    public double getDoubleRef() {
        return Integer.toUnsignedLong(this.hashCode());
    }

    /**
     * Returns a boolean representation of the typeglob reference.
     * This always returns true, indicating the presence of the typeglob.
     *
     * @return Always true.
     */
    public boolean getBooleanRef() {
        return true;
    }

    /**
     * Returns a boolean indicating whether the typeglob is defined.
     *
     * @return Always true, as typeglobs are always considered defined.
     */
    public boolean getDefinedBoolean() {
        return true;
    }

    /**
     * Gets the scalar value of the typeglob.
     *
     * @return A RuntimeScalar representing the typeglob.
     */
    public RuntimeScalar scalar() {
        return this;
    }

    /**
     * Retrieves the boolean value of the typeglob.
     *
     * @return Always true, indicating the presence of the typeglob.
     */
    public boolean getBoolean() {
        return true;
    }

    /**
     * Creates a reference to the typeglob.
     *
     * @return A RuntimeScalar representing the reference to the typeglob.
     */
    public RuntimeScalar createReference() {
        RuntimeScalar ret = new RuntimeScalar();
        ret.type = RuntimeScalarType.GLOBREFERENCE;
        ret.value = this;
        return ret;
    }

    /**
     * Gets the list value of the typeglob.
     *
     * @return A RuntimeList containing the scalar representation of the typeglob.
     */
    public RuntimeList getList() {
        return new RuntimeList(this.scalar());
    }

    /**
     * Adds itself to a RuntimeScalar.
     *
     * @param scalar The RuntimeScalar to which this typeglob will be added.
     * @return The updated RuntimeScalar.
     */
    public RuntimeScalar addToScalar(RuntimeScalar scalar) {
        return scalar.set(this);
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
     * The keys() operator for typeglobs.
     *
     * @return Throws an IllegalStateException as typeglobs do not support keys.
     */
    public RuntimeArray keys() {
        throw new PerlCompilerException("Type of arg 1 to keys must be hash or array");
    }

    /**
     * The values() operator for typeglobs.
     *
     * @return Throws an IllegalStateException as typeglobs do not support values.
     */
    public RuntimeArray values() {
        throw new PerlCompilerException("Type of arg 1 to values must be hash or array");
    }

    /**
     * The each() operator for typeglobs.
     *
     * @return Throws an IllegalStateException as typeglobs do not support each.
     */
    public RuntimeList each() {
        throw new PerlCompilerException("Type of arg 1 to each must be hash or array");
    }

    /**
     * Performs the chop operation on the typeglob.
     *
     * @return Throws an IllegalStateException as chop is not implemented for typeglobs.
     */
    public RuntimeScalar chop() {
        throw new PerlCompilerException("chop glob is not implemented");
    }

    /**
     * Performs the chomp operation on the typeglob.
     *
     * @return Throws an IllegalStateException as chomp is not implemented for typeglobs.
     */
    public RuntimeScalar chomp() {
        throw new PerlCompilerException("chomp glob is not implemented");
    }

    /**
     * Returns an iterator over the elements of type RuntimeScalar.
     *
     * @return An Iterator<RuntimeScalar> for iterating over the elements.
     */
    public Iterator<RuntimeScalar> iterator() {
        return super.iterator();
    }

    /**
     * Gets the Glob alias into an Array.
     *
     * @param arr The RuntimeArray to which the alias will be added.
     * @return The updated RuntimeArray.
     */
    public RuntimeArray setArrayOfAlias(RuntimeArray arr) {
        arr.elements.add(this.scalar());
        return arr;
    }

    /**
     * Undefines the elements of the typeglob.
     * This method clears all slots (CODE, FORMAT, SCALAR, ARRAY, HASH) and invalidates the method resolution cache.
     *
     * @return The current RuntimeGlob instance after undefining its elements.
     */
    public RuntimeGlob undefine() {
        releaseGeneratedSlots();
        if (namespaceMove != null) {
            releaseDetachedComponentsIfUnowned();
            return this;
        }
        if (globName == null && retainsDetachedComponents()) {
            releaseDetachedComponentsIfUnowned();
            return this;
        }
        if (isHintsGlobName(this.globName)) {
            HintHashRegistry.clearCurrentHintHash();
        }
        if (isStashGlobName(this.globName)) {
            // `undef *Pkg::` removes the stash slot from the parent package but
            // does not anonymize previously-blessed objects (Perl semantics: old
            // refs keep their package name; only `undef %Pkg::` anonymizes).
            // Just clear the symbol table contents.
            String prefix = this.globName;
            GlobalVariable.clearStashAlias(prefix);
            GlobalVariable.scalarSlots().keySet().removeIf(k -> k.startsWith(prefix));
            GlobalVariable.globalArrays.keySet().removeIf(k -> k.startsWith(prefix));
            GlobalVariable.globalHashes.keySet().removeIf(k -> k.startsWith(prefix));
            GlobalVariable.globalCodeRefs.keySet().removeIf(k -> k.startsWith(prefix));
            GlobalVariable.removeGlobalIORefsForNamespace(prefix);
            GlobalVariable.globalFormatRefs.keySet().removeIf(k -> k.startsWith(prefix));
            GlobalVariable.invalidateStashEnumerationCache();
            // Drop the stash hash view so it's empty.
            new RuntimeStash(prefix).elements.clear();
            InheritanceResolver.invalidateCache();
            GlobalVariable.clearPackageCache();
            return this;
        }
        // Undefine CODE
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(this.globName);
        RuntimeCode removedStashCode = codeRef.value instanceof RuntimeCode code
                ? code : null;
        codeRef.set(new RuntimeScalar());
        if (removedStashCode != null) {
            removedStashCode.noteStashOwnerReleased();
        }
        // The CODE scalar can be pinned separately from the stash-map entry.
        // Undefining a whole glob must invalidate root indexes even when that
        // scalar was not marked as a package-global root itself.
        GlobalVariable.noteGlobalCodeRefSlotMutation(codeRef, this.globName);

        // Invalidate the method resolution cache
        InheritanceResolver.invalidateCache();

        // Undefine FORMAT
        GlobalVariable.getGlobalFormatRef(this.globName).undefineFormat();

        // Release a mutable scalar's current value first so tracked objects run
        // DESTROY immediately. A typeglob scalar slot can also directly alias
        // a read-only constant (for example after `*a = "a"`); that referent
        // cannot and need not be cleared.
        // A scalar that Perl code has taken a reference to must keep its value:
        // the referent outlives the typeglob, so re-installing the saved
        // reference restores the original value (Symbol::Util::delete_glob).
        RuntimeScalar oldScalar = GlobalVariable.scalarSlots().get(this.globName);
        if (oldScalar instanceof ScalarSpecialVariable special
                && special.variableId == ScalarSpecialVariable.Id.HINTS) {
            HintHashRegistry.clearCurrentHintHash();
        }
        if (oldScalar != null && !(oldScalar instanceof RuntimeScalarReadOnly)
                && !(oldScalar instanceof ScalarSpecialVariable)
                && !oldScalar.referencedByScalarReference) {
            oldScalar.undefine();
        }
        // Replace the slot in either case. Undefining the glob severs aliases;
        // it must not leave a read-only constant installed as the glob's SV.
        GlobalVariable.aliasGlobalVariable(this.globName, new RuntimeScalar());

        // Undefine ARRAY - Perl detaches the AV from the typeglob, so
        // `defined *Pkg::name{ARRAY}` becomes false afterwards. The container
        // itself only dies when nothing else refers to it; a Perl-level
        // reference must retain the body so installing it through
        // `*Pkg::name = $ref` restores the contents.
        RuntimeArray oldArray = GlobalVariable.globalArrays.remove(this.globName);
        if (isUnderscoreGlobName(this.globName)) {
            PerlRuntime.current().executionState().explicitlyUndefinedGlobArraySlots.add(this.globName);
        }
        if (oldArray != null && oldArray.isRefCountUntracked()) oldArray.undefine();
        // Keep an empty @ISA slot after undefining a glob. A later
        // `*Class::ISA = *Empty` must alias that empty source rather than
        // rediscovering Class's former inheritance array through the alias
        // group.
        if (this.globName.endsWith("::ISA")) {
            RuntimeArray emptyIsa = GlobalVariable.markPackageGlobalRoot(new RuntimeArray());
            emptyIsa.markIsaArray();
            GlobalVariable.globalArrays.put(this.globName, emptyIsa);
        }

        // HASH follows the same detached-but-live-reference semantics.
        RuntimeHash oldHash = GlobalVariable.globalHashes.remove(this.globName);
        if (oldHash != null && oldHash.isRefCountUntracked()) oldHash.undefine();

        // Undefine IO - detach the handle from the symbol without closing it,
        // so a saved *Pkg::name{IO} reference can be re-installed later.
        RuntimeGlob ioGlob = GlobalVariable.getExistingGlobalIO(this.globName);
        if (ioGlob != null) {
            ioGlob.replaceIOScalar(new RuntimeScalar());
            GlobalVariable.hideIORefAfterStashDelete(this.globName);
        }
        if (ioGlob != this) {
            replaceIOScalar(new RuntimeScalar());
        }
        GlobalVariable.invalidateStashEnumerationCache();

        return this;
    }

    /** Clear this anonymous glob when it is itself a scalar lvalue. */
    private RuntimeScalar undefineScalarValue() {
        return super.undefine();
    }

    /**
     * Runtime helper for the {@code undef EXPR} operator when EXPR is a scalar
     * lvalue.  A stash entry ({@code undef $Pkg::{name}}) is a typeglob, and
     * Perl empties the whole glob in that case; every other scalar target is
     * simply assigned {@code undef}.
     *
     * <p>Note that this is deliberately different from the assignment
     * {@code $Pkg::{name} = undef}, which Perl treats as an undefined value
     * assigned to a typeglob (a warning and no slot change).
     *
     * @param target The evaluated lvalue.
     * @return The undefined value.
     */
    public static RuntimeScalar undefineScalarLvalue(RuntimeBase target) {
        if (target instanceof RuntimeBaseProxy proxy) {
            RuntimeScalar lvalue = proxy.resolveLvalue();
            if (lvalue instanceof RuntimeGlob glob) {
                return undefineScalarGlobLvalue(glob);
            }
        }
        if (target instanceof RuntimeGlob glob) {
            return undefineScalarGlobLvalue(glob);
        }
        return new RuntimeScalar().addToScalar((RuntimeScalar) target);
    }

    private static RuntimeScalar undefineScalarGlobLvalue(RuntimeGlob glob) {
        if (glob.globName != null) {
            glob.undefine();
        } else {
            glob.undefineScalarValue();
        }
        return new RuntimeScalar();
    }

    @Override
    public void dynamicSaveState() {
        dynamicSaveState(null);
    }

    private static boolean initializesSingleSlot(RuntimeScalar initializer) {
        if (initializer == null) return false;
        return switch (initializer.type) {
            case ARRAYREFERENCE, HASHREFERENCE, CODE, FORMAT -> true;
            case GLOBREFERENCE -> initializer.value instanceof RuntimeIO;
            case REFERENCE -> !(initializer.value instanceof RuntimeScalar scalar && scalar.type == GLOB);
            default -> false;
        };
    }

    void dynamicSaveState(RuntimeScalar initializer) {
        boolean preserveAggregateSiblings = initializesSingleSlot(initializer);
        // A whole-glob alias names the GV identity current at assignment
        // time. Preserve aliases that target this canonical name before the
        // localized binding is replaced with a temporary glob.
        String preservedGlobIdentity = preserveAggregateSiblings
                ? null : GlobalVariable.detachAliasedGlobForLocalization(this.globName);
        String savedGlobAliasTarget = preservedGlobIdentity != null
                ? preservedGlobIdentity : GlobalVariable.globAliases.get(this.globName);
        if (!preserveAggregateSiblings) GlobalVariable.restoreGlobAlias(this.globName, null);

        // Whole-glob aliases can still name this displaced GV while the
        // original stash name points to the fresh localized GV.
        String previousAggregateLookupName = savedAggregateLookupName;
        if (preservedGlobIdentity != null) savedAggregateLookupName = preservedGlobIdentity;

        // Capture pre-existence so we can faithfully restore an absent slot
        // (rather than leaving an empty placeholder behind that would make
        // `defined *glob{ARRAY|HASH}` lie after `local(*glob) = $val`).
        // Use direct map access so we don't auto-vivify the slot here.
        RuntimeScalar savedScalar = GlobalVariable.scalarSlots().get(this.globName);
        RuntimeArray savedArray = GlobalVariable.globalArrays.get(this.globName);
        RuntimeHash savedHash = GlobalVariable.globalHashes.get(this.globName);
        RuntimeScalar savedCode = GlobalVariable.globalCodeRefs.get(this.globName);
        RuntimeFormat savedFormat = GlobalVariable.globalFormatRefs.get(this.globName);
        PerlOwnerSlot savedFormatOwner = null;
        if (savedFormat != null) {
            // The saved GV still owns its format until this scope restores it.
            savedFormatOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.PACKAGE_FORMAT_SLOT);
            savedFormatOwner.acquirePackageFormatIdentity(savedFormat);
        }
        RuntimeScalar savedPseudoConstant =
                GlobalVariable.getGlobalPseudoConstant(this.globName);
        RuntimeScalar savedCompactStashValue =
                GlobalVariable.getGlobalCompactStashValue(this.globName);
        java.util.List<String> codeAliasGroup = GlobalVariable.isInGlobAliasGroup(this.globName)
                ? GlobalVariable.getGlobAliasGroup(this.globName) : java.util.List.of(this.globName);
        java.util.Map<String, RuntimeScalar> savedAliasedCodes = new java.util.HashMap<>();
        for (String alias : codeAliasGroup) {
            savedAliasedCodes.put(alias, GlobalVariable.globalCodeRefs.get(alias));
        }
        // Save the current IO object reference (not its state) so we can restore it later.
        // This allows captured glob references to keep the "local" IO even after restore.
        RuntimeScalar savedIO = this.IO;
        String savedIOGlobName = savedIO != null && savedIO.value instanceof RuntimeIO runtimeIO
                ? runtimeIO.globName : null;
        boolean savedIOVisible = GlobalVariable.isVisibleGlobalIORef(this.globName);
        // Save selectedHandle if this glob's IO is the currently selected handle.
        // This is needed for local(*STDOUT) to correctly restore selectedHandle
        // after Capture::Tiny or similar modules localize STDOUT.
        RuntimeIO savedSelectedHandle = null;
        boolean isSelectedHandle = false;
        if (this.IO != null && this.IO.value instanceof RuntimeIO rio && rio == RuntimeIO.getSelectedHandle()) {
            savedSelectedHandle = RuntimeIO.getSelectedHandle();
            isSelectedHandle = true;
        } else if (this.IO != null && this.IO.type == TIED_SCALAR && this.IO.value == RuntimeIO.getSelectedHandle()) {
            savedSelectedHandle = RuntimeIO.getSelectedHandle();
            isSelectedHandle = true;
        }
        globSlotStack().push(new GlobSlotSnapshot(this.globName,
                savedScalar, savedArray, savedHash,
                savedCode, savedAliasedCodes, savedGlobAliasTarget, savedIO, savedSelectedHandle, savedIOVisible,
                savedIOGlobName, savedPseudoConstant, savedCompactStashValue, savedFormatOwner,
                preserveAggregateSiblings, previousAggregateLookupName, RuntimeCode.argsStackDepth()));

        // A bare local glob has no aggregate slots until first use. A
        // reference initializer assigns a single slot of the existing GP, so
        // its unaffected aggregate siblings keep their original identities.
        GlobalVariable.scalarSlots().put(this.globName, GlobalVariable.markPackageGlobalRoot(new RuntimeScalar()));
        if (!preserveAggregateSiblings) {
            GlobalVariable.globalArrays.remove(this.globName);
            GlobalVariable.globalHashes.remove(this.globName);
        }
        if (savedArray != null) InheritanceResolver.invalidateCache();
        RuntimeScalar newCode = new RuntimeScalar();
        GlobalVariable.markPackageGlobalRoot(newCode);
        // The saved GP owns its CV before the last visible name is replaced.
        GlobalVariable.enterLocalizedCodeRef(this.globName, savedCode);
        // A localized whole-glob alias still addresses one temporary CODE
        // slot.  In particular, `*A = *Base::method; local *A = sub { ... }`
        // must make Base::method visible to MRO until the scope unwinds.
        for (String alias : codeAliasGroup) {
            GlobalVariable.globalCodeRefs.put(alias, newCode);
        }
        if (savedCode != null && savedCode.value instanceof RuntimeCode savedCodeObj) {
            savedCodeObj.noteStashOwnerReleased();
        }
        // Also redirect pinnedCodeRefs to the new empty code for the local scope.
        // Without this, getGlobalCodeRef() returns the saved (pinned) object, and
        // assignments during the local scope would mutate the saved snapshot instead
        // of the new empty code, making the restore a no-op.
        for (String alias : codeAliasGroup) {
            GlobalVariable.replacePinnedCodeRef(alias, newCode);
        }
        // A FORMAT definition belongs to this GV. A localized GV starts
        // without it, while aliases and references can still use the old one.
        GlobalVariable.globalFormatRefs.remove(this.globName);

        // Create a NEW RuntimeGlob for the local scope and install it in globalIORefs.
        // This matches Perl 5 behavior where `local *FH` replaces the stash entry with a fresh GV.
        // References captured during the local scope (e.g. \do { local *FH }) will point to the
        // new glob, which remains valid after the local scope ends and this old glob is restored.
        RuntimeGlob newGlob = new RuntimeGlob(this.globName);
        newGlob.setLocalizedOriginalIO(this.IO);
        // IO::Scalar stores state through *$self->{Key} on an escaped
        // localized filehandle. Keep that state separate from %FH.
        newGlob.arrowHashSlot = new RuntimeHash();

        // If the old glob's IO was the selected handle, initialize the new glob
        // with a stub RuntimeIO and point selectedHandle to it. This way, when
        // open(*STDOUT, ...) later calls setIO on the new glob, it will see
        // oldIO == selectedHandle and correctly update selectedHandle to the new IO.
        // This ensures that `print` without explicit filehandle follows the
        // localized glob (matching Perl 5 name-based resolution).
        if (isSelectedHandle) {
            RuntimeIO stubIO = new RuntimeIO();
            stubIO.globName = this.globName;
            newGlob.replaceIOScalar(new RuntimeScalar(stubIO));
        }

        GlobalVariable.replaceGlobalIO(this.globName, newGlob);
        if (isSelectedHandle) {
            // Selection also captures the visible glob identity. Install the
            // localized glob first, rather than retaining the outer GV.
            RuntimeIO.setSelectedHandle((RuntimeIO) newGlob.IO.value);
        }
    }

    @Override
    public void dynamicRestoreState() {
        GlobSlotSnapshot snap = globSlotStack().pop();

        GlobalVariable.restoreGlobAlias(snap.globName, snap.globAliasTarget);
        // Whole-glob localization temporarily promotes the stash entry.  Its
        // compact hash representation is a separate part of the GV state and
        // must return with the saved slots (not remain cleared by the local
        // assignment).
        GlobalVariable.clearGlobalPseudoConstant(snap.globName);
        if (snap.pseudoConstant != null) {
            GlobalVariable.setGlobalPseudoConstant(snap.globName, snap.pseudoConstant);
        }
        if (snap.compactStashValue != null) {
            GlobalVariable.setGlobalCompactStashValue(snap.globName, snap.compactStashValue);
        }

        // Restore the saved IO object reference on this (old) glob.
        replaceIOScalar(snap.io);
        if (this.IO != null && this.IO.value instanceof RuntimeIO runtimeIO) {
            String restoredIoGlobName = snap.savedIOGlobName;
            runtimeIO.globName = restoredIoGlobName != null
                    ? restoredIoGlobName : snap.globName;
        }

        // Put this (old) glob back in globalIORefs, replacing the local scope's glob.
        // Any references captured during the local scope still point to the local glob,
        // which is now an independent orphaned glob (matching Perl 5 GV behavior).
        RuntimeGlob localizedGlob = GlobalVariable.getExistingGlobalIO(snap.globName);
        RuntimeIO restoredIO = this.IO != null && this.IO.value instanceof RuntimeIO io
                ? io : null;
        RuntimeIO localizedIO = localizedGlob != null && localizedGlob != this
                && localizedGlob.IO != null && localizedGlob.IO.value instanceof RuntimeIO io
                        ? io : null;
        if (localizedIO != null && localizedIO != restoredIO) {
            // A localized glob's input handle stops being the active input
            // when the old glob is restored. Do not let its retained readline
            // record decorate a later, unrelated die in the caller.
            if (RuntimeIO.getLastReadlineHandle() == localizedIO) {
                RuntimeIO.setLastReadlineHandle(null);
            }
            if (RuntimeIO.getLastAccessedHandle() == localizedIO) {
                RuntimeIO.setLastAccessedHandle(null);
            }
        }
        if (localizedGlob != null && localizedGlob != this
                && localizedGlob.IO != null
                && localizedGlob.IO.type == TIED_SCALAR
                && localizedGlob.IO.value instanceof TieHandle tieHandle) {
            // The localized glob is being removed from the active stash.  Its
            // tied IO wrapper owns the handler reference and must release it
            // at scope exit, just as a tied scalar/array/hash does.
            tieHandle.releaseTiedObject();
        }
        GlobalVariable.replaceGlobalIO(snap.globName, this);
        if (snap.savedSelectedHandle != null) {
            // Reinstall the original GV before selection captures its identity;
            // otherwise implicit print resolves the closed localized IO slot.
            RuntimeIO.setSelectedHandle(snap.savedSelectedHandle);
        }

        // Restore saved objects directly - they were never mutated, so no
        // dynamicRestoreState() call is needed.
        // A null saved value means the slot did not exist before the local
        // scope; remove the placeholder we may have lazily created during the
        // scope so that `defined *glob{SLOT}` reports false again.
        RuntimeScalar displacedScalar = GlobalVariable.scalarSlots().get(snap.globName);
        if (displacedScalar != null
                && displacedScalar != snap.scalar
                // `*SYM = \\$lexical` makes this slot share the source
                // scalar container. Clearing the displaced slot in place
                // would also undefine that lexical; its own scope/owner
                // cleanup is responsible for DESTROY when it leaves.
                && !displacedScalar.referencedByScalarReference
                && displacedScalar.value instanceof RuntimeBase displacedBase
                && hasDestroyMethod(displacedBase)) {
            // Whole-glob localization installs a fresh scalar container.
            // Replacing that map entry directly would otherwise bypass the
            // normal reference-release path and suppress DESTROY for values
            // assigned only within the local scope.
            displacedScalar.set(new RuntimeScalar());
        }
        if (snap.scalar != null) {
            GlobalVariable.markPackageGlobalRoot(snap.scalar);
            GlobalVariable.scalarSlots().put(snap.globName, snap.scalar);
        } else {
            GlobalVariable.scalarSlots().remove(snap.globName);
        }
        List<String> aggregateNames = snap.preserveAggregateSiblings
                ? GlobalVariable.getGlobAliasGroup(snap.globName) : List.of(snap.globName);
        if (snap.hash != null) GlobalVariable.markPackageGlobalRoot(snap.hash);
        if (snap.array != null) GlobalVariable.markPackageGlobalRoot(snap.array);
        for (String name : aggregateNames) {
            if (snap.hash == null) GlobalVariable.globalHashes.remove(name);
            else GlobalVariable.globalHashes.put(name, snap.hash);
            if (snap.array == null) GlobalVariable.globalArrays.remove(name);
            else GlobalVariable.globalArrays.put(name, snap.array);
        }
        savedAggregateLookupName = snap.previousAggregateLookupName;

        // Retire the local CODE slot's own counted edge before restoring the
        // saved stash entry. The scalar owner token identifies which count this
        // slot acquired; a positive referent count alone cannot prove this CODE
        // slot is the edge to decrement.
        RuntimeScalar localCode = GlobalVariable.globalCodeRefs.get(snap.globName);
        RuntimeCode removedLocalCodeForStashRelease = null;
        PerlOwnerSlot localCodeOwner = localCode == null ? null : localCode.countedOwnerSlot();
        boolean hasExactLocalCodeOwner = localCode != null && localCode.refCountOwned
                && localCodeOwner != null && localCodeOwner.isActive()
                && localCodeOwner.referent() == localCode.value;
        if (localCode != null && (localCode.type & REFERENCE_BIT) != 0
                && localCode.value instanceof RuntimeBase localBase
                // A CV can have other counted stash slots while this localized
                // slot still owns its own exact token. Retire that token on
                // restore; only keep the conservative guard for legacy slots
                // whose decrement has no identity proof.
                && (hasExactLocalCodeOwner
                    || !(localBase instanceof RuntimeCode code && code.hasCountedCodeSlots))) {
            if (localBase instanceof RuntimeCode localCodeObj) {
                removedLocalCodeForStashRelease = localCodeObj;
            }
            if (localCode.refCountOwned) {
                MortalList.releaseCountedOwnerImmediately(
                        localCode, "RuntimeGlob.restoreLocalizedCodeRef");
            } else if (localCode.hasCodeSlotBinding() && localBase.refCount > 0) {
                // Older direct CODE-slot stores did not create a scalar owner
                // token. The current stash binding is the exact storage proof;
                // attach that existing count to a token before normal release.
                RuntimeScalar.adoptExistingCountedOwnerForCurrentValue(
                        localCode, localBase, PerlOwnerSlot.Kind.CODE_SLOT,
                        "RuntimeGlob.restoreLocalizedCodeRef");
                MortalList.releaseCountedOwnerImmediately(
                        localCode, "RuntimeGlob.restoreLocalizedCodeRef");
            } else if (localBase.isRefCountTracked() && localBase.refCount == 0
                    && localBase instanceof RuntimeCode) {
                DestroyDispatch.callDestroy(localBase);
            }
        }
        for (var entry : snap.aliasedCodes.entrySet()) {
            if (entry.getValue() != null) {
                GlobalVariable.markPackageGlobalRoot(entry.getValue());
                GlobalVariable.globalCodeRefs.put(entry.getKey(), entry.getValue());
            } else {
                GlobalVariable.globalCodeRefs.remove(entry.getKey());
            }
        }
        if (snap.code != null && snap.code.value instanceof RuntimeCode restoredCode) {
            restoredCode.hadStashRef = true;
        }
        if (removedLocalCodeForStashRelease != null) {
            removedLocalCodeForStashRelease.noteStashOwnerReleased();
        }
        // Also restore the pinned code ref so getGlobalCodeRef() returns the
        // original code object again.
        for (var entry : snap.aliasedCodes.entrySet()) {
            GlobalVariable.replacePinnedCodeRef(entry.getKey(), entry.getValue());
        }
        GlobalVariable.exitLocalizedCodeRef(snap.globName, snap.code);
        InheritanceResolver.invalidateCache();

        if (snap.formatOwner != null) {
            GlobalVariable.globalFormatRefs.put(snap.globName, (RuntimeFormat) snap.formatOwner.referent());
            snap.formatOwner.release();
        } else {
            GlobalVariable.globalFormatRefs.remove(snap.globName);
        }
        // Restoring the other glob slots may mark the stash entry visible as a
        // side effect. Reapply the saved IO-slot visibility last so a deleted
        // standard handle does not leak back into the runtime's stash view.
        if (!snap.ioWasVisible) {
            GlobalVariable.hideIORefAfterStashDelete(snap.globName);
        }
    }

    private record GlobSlotSnapshot(
            String globName,
            RuntimeScalar scalar,
            RuntimeArray array,
            RuntimeHash hash,
            RuntimeScalar code,
            java.util.Map<String, RuntimeScalar> aliasedCodes,
            String globAliasTarget,
            RuntimeScalar io,
            RuntimeIO savedSelectedHandle,
            boolean ioWasVisible,
            String savedIOGlobName,
            RuntimeScalar pseudoConstant,
            RuntimeScalar compactStashValue,
            PerlOwnerSlot formatOwner,
            boolean preserveAggregateSiblings,
            String previousAggregateLookupName,
            int argsStackDepth) {
    }

    private static boolean hasDestroyMethod(RuntimeBase base) {
        String className = NameNormalizer.getBlessStr(base.blessId);
        return className != null && DestroyDispatch.classHasDestroy(base.blessId, className);
    }
}
