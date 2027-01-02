package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.backend.jvm.CustomClassLoader;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runtime-owned Perl global state.
 *
 * <p>Phases 8a through 8e own scalar/array/hash values, CODE-slot state,
 * named IO/format slots, glob/stash identity, declarations, and package
 * services.</p>
 */
public final class GlobalRuntimeState {
    private static final int COMPILED_CODE_REF_RANGE_SIZE = 1_000_000;
    private static final AtomicInteger NEXT_THREAD_COMPILED_CODE_REF_BASE =
            new AtomicInteger(COMPILED_CODE_REF_RANGE_SIZE);
    private final Map<String, RuntimeScalar> scalarValues = new HashMap<>();
    private final Map<String, PerlOwnerSlot> packageScalarOwnerSlots = new HashMap<>();
    private final Map<String, RuntimeArray> arrayValues = new HashMap<>();
    private final Map<String, PerlOwnerSlot> packageArrayOwnerSlots = new HashMap<>();
    private final Map<String, RuntimeHash> hashValues = new HashMap<>();
    private final Map<String, PerlOwnerSlot> packageHashOwnerSlots = new HashMap<>();
    private final Map<String, RuntimeScalar> foreachScalarAliases = new HashMap<>();
    private final Map<String, RuntimeScalar> temporaryScalarAliases = new HashMap<>();
    private final Map<String, Boolean> importedSubs = new HashMap<>();
    private final Map<String, Boolean> subsPragmaDeclarations = new HashMap<>();
    private final Map<String, Boolean> operatorOverrideGlobs = new HashMap<>();
    /** Names promoted to full GVs by an explicit runtime typeglob assignment. */
    private final Map<String, Boolean> explicitGlobAssignments = new HashMap<>();
    /** Inherited CODE names made visible by a compile-time `use` import lookup. */
    private final Map<String, String> inheritedStashCodeAliases = new HashMap<>();
    private final Map<String, RuntimeScalar> codeRefs = new HashMap<>();
    private final Map<String, RuntimeScalar> pseudoConstants = new HashMap<>();
    private final Map<String, RuntimeScalar> pseudoConstantOwners = new HashMap<>();
    /** Compact values stored directly in a package stash before GV promotion. */
    private final Map<String, RuntimeScalar> compactStashValues = new HashMap<>();
    private final Map<String, RuntimeScalar> compactStashOwners = new HashMap<>();
    private final Map<String, RuntimeScalar> pinnedCodeRefs = new HashMap<>();
    private final Set<String> deletedCodeRefPins = new HashSet<>();
    private final Map<Integer, RuntimeScalar> compiledCodeRefs = new HashMap<>();
    /** Weak observers dispatch visible CODE-slot changes to their owning optrees. */
    private final CompiledDirectCallSiteRegistry compiledDirectCallSites =
            new CompiledDirectCallSiteRegistry();
    private final Map<String, Integer> localizedCodeRefDepth = new HashMap<>();
    private final IdentityHashMap<RuntimeScalar, ArrayList<String>> displacedLocalizedCodeRefs =
            new IdentityHashMap<>();
    private final Map<String, RuntimeGlob> ioSlots = new HashMap<>();
    private final Map<String, PerlOwnerSlot> packageIoGlobOwnerSlots = new HashMap<>();
    private final Map<String, RuntimeFormat> formatSlots = new HashMap<>();
    private final Map<String, PerlOwnerSlot> packageFormatOwnerSlots = new HashMap<>();
    private final Set<String> hiddenIoSlotsAfterStashDelete = new HashSet<>();
    /** Packages whose current stashes were made anonymous by undef %Pkg::. */
    private final Set<String> anonymousStashPackages = new HashSet<>();
    /** Packages whose stashes were removed by delete $parent::{"Pkg::"}. */
    private final Set<String> freedStashPackages = new HashSet<>();
    private final Map<String, String> stashAliases = new HashMap<>();
    private final Map<String, String> resolvedStashAliases = new HashMap<>();
    private final GlobAliasTable globAliases = new GlobAliasTable();
    /** Glob names that received a CODE reference by glob assignment (Perl GvASSUMECV). */
    private final java.util.Set<String> assumedCodeGlobs = new java.util.HashSet<>();
    private final Map<String, List<HashSpecialVariable.StashEntryName>> stashEntryCache =
            new HashMap<>();
    private final Map<String, Boolean> packageExistsCache = new HashMap<>();
    /** The pin that currently reads each linked package scalar; detached pins are removed. */
    private final Map<String, ScalarPin> attachedScalarPins = new HashMap<>();
    private volatile RuntimeScalar warningScopeScalar;
    private final Set<String> declaredGlobalVariables = new HashSet<>();
    private final Set<String> declaredGlobalArrays = new HashSet<>();
    private final Set<String> declaredGlobalHashes = new HashSet<>();
    private final Set<String> implicitArraySlots = new HashSet<>();
    private final Set<String> implicitHashSlots = new HashSet<>();
    private final Set<String> classNames = new HashSet<>();
    private final Map<String, Set<String>> classFields = new HashMap<>();
    private final Map<String, Set<String>> classParameters = new HashMap<>();
    private final Set<String> strictParameterClasses = new HashSet<>();
    private final Set<String> hashRepresentationClasses = new HashSet<>();
    private final Set<String> keyRepresentationClasses = new HashSet<>();
    private final Set<String> buildArgsClasses = new HashSet<>();
    private final Set<String> generatedClassConstructors = new HashSet<>();
    private final Map<String, String> classParents = new HashMap<>();
    private final Map<String, String> packageVersions = new HashMap<>();
    private CustomClassLoader generatedClassLoader =
            new CustomClassLoader(GlobalVariable.class.getClassLoader());
    private int nextCompiledCodeRefId = 1;
    private long stashEnumerationVersion;
    private final Set<String> absentPackages = new HashSet<>();
    private long absentPackagesVersion = -1;
    private long codeRefVersion;
    private long cachedStashEnumerationVersion = -1;
    private boolean coreGlobalsInitialized;
    private final AtomicLong scalarBindingVersion = new AtomicLong();

    /** Core package scalar slots owned by this runtime. */
    public Map<String, RuntimeScalar> scalarValues() {
        return scalarValues;
    }

    Map<String, PerlOwnerSlot> packageScalarOwnerSlots() {
        return packageScalarOwnerSlots;
    }

    void rebuildPackageScalarOwnerSlots() {
        for (PerlOwnerSlot ownerSlot : packageScalarOwnerSlots.values()) {
            RuntimeScalar previous = ownerSlot.referent() instanceof RuntimeScalar scalar
                    ? scalar : null;
            ownerSlot.release();
            if (previous != null) previous.refreshUntrackedReferenceOwner();
        }
        packageScalarOwnerSlots.clear();
        for (Map.Entry<String, RuntimeScalar> entry : scalarValues.entrySet()) {
            RuntimeScalar scalar = entry.getValue();
            if (scalar == null) continue;
            PerlOwnerSlot ownerSlot = new PerlOwnerSlot(
                    PerlOwnerSlot.Kind.PACKAGE_SCALAR_SLOT);
            ownerSlot.acquirePackageScalarIdentity(scalar);
            packageScalarOwnerSlots.put(entry.getKey(), ownerSlot);
            scalar.refreshUntrackedReferenceOwner();
        }
    }

    Map<String, PerlOwnerSlot> packageArrayOwnerSlots() {
        return packageArrayOwnerSlots;
    }

    Map<String, PerlOwnerSlot> packageHashOwnerSlots() {
        return packageHashOwnerSlots;
    }

    void rebuildPackageAggregateOwnerSlots() {
        releasePackageAggregateOwnerSlots(packageArrayOwnerSlots, false);
        releasePackageAggregateOwnerSlots(packageHashOwnerSlots, false);
        rebuildPackageAggregateOwnerSlots(arrayValues, packageArrayOwnerSlots);
        rebuildPackageAggregateOwnerSlots(hashValues, packageHashOwnerSlots);
    }

    private static void rebuildPackageAggregateOwnerSlots(
            Map<String, ? extends RuntimeBase> values,
            Map<String, PerlOwnerSlot> slots) {
        for (Map.Entry<String, ? extends RuntimeBase> entry : values.entrySet()) {
            RuntimeBase aggregate = entry.getValue();
            if (aggregate == null) continue;
            PerlOwnerSlot ownerSlot = new PerlOwnerSlot(
                    PerlOwnerSlot.Kind.PACKAGE_AGGREGATE_SLOT);
            ownerSlot.acquirePackageAggregateIdentity(aggregate);
            slots.put(entry.getKey(), ownerSlot);
        }
    }

    private static void releasePackageAggregateOwnerSlots(
            Map<String, PerlOwnerSlot> slots, boolean finalRelease) {
        for (PerlOwnerSlot ownerSlot : slots.values()) {
            RuntimeBase aggregate = ownerSlot.referent();
            ownerSlot.release();
            if (finalRelease) WeakRefRegistry.onStrongOwnerSlotReleased(aggregate);
        }
        slots.clear();
    }

    long scalarBindingVersion() {
        return scalarBindingVersion.get();
    }

    void invalidateScalarBindingCache() {
        scalarBindingVersion.incrementAndGet();
        warningScopeScalar = null;
    }

    /**
     * Invalidate after one package scalar slot changed. Only a change to the
     * warning-scope slot itself can replace the cached warning-scope scalar;
     * implicit-topic foreach rebinds {@code $_} on every iteration and must
     * not force every call in the loop body to repeat the global lookup.
     */
    void invalidateScalarBindingCache(String key) {
        scalarBindingVersion.incrementAndGet();
        if (key == null || GlobalContext.WARNING_SCOPE.equals(key)) {
            warningScopeScalar = null;
        }
    }

    /** Core package array slots owned by this runtime. */
    public Map<String, RuntimeArray> arrayValues() {
        return arrayValues;
    }

    /** Core package hash slots owned by this runtime. */
    public Map<String, RuntimeHash> hashValues() {
        return hashValues;
    }

    Map<String, RuntimeScalar> foreachScalarAliases() {
        return foreachScalarAliases;
    }

    Map<String, RuntimeScalar> temporaryScalarAliases() {
        return temporaryScalarAliases;
    }

    public Map<String, RuntimeScalar> codeRefs() {
        return codeRefs;
    }

    Map<String, Boolean> importedSubs() {
        return importedSubs;
    }

    Map<String, Boolean> subsPragmaDeclarations() {
        return subsPragmaDeclarations;
    }

    Map<String, Boolean> operatorOverrideGlobs() {
        return operatorOverrideGlobs;
    }

    Map<String, Boolean> explicitGlobAssignments() {
        return explicitGlobAssignments;
    }

    Map<String, String> inheritedStashCodeAliases() {
        return inheritedStashCodeAliases;
    }

    Map<String, RuntimeScalar> pseudoConstants() {
        return pseudoConstants;
    }

    Map<String, RuntimeScalar> pseudoConstantOwners() {
        return pseudoConstantOwners;
    }

    Map<String, RuntimeScalar> compactStashValues() {
        return compactStashValues;
    }

    Map<String, RuntimeScalar> compactStashOwners() {
        return compactStashOwners;
    }

    Map<String, RuntimeScalar> pinnedCodeRefs() {
        return pinnedCodeRefs;
    }

    Set<String> deletedCodeRefPins() {
        return deletedCodeRefPins;
    }

    synchronized RuntimeScalar getCompiledCodeRef(int id) {
        return compiledCodeRefs.get(id);
    }

    synchronized void registerCompiledDirectCallSite(
            String key, String alias, CompiledDirectCallSite callSite) {
        compiledDirectCallSites.register(key, alias, callSite);
    }

    static <T> void registerCompiledDirectCallSite(
            List<WeakReference<T>> sites, T callSite) {
        if (callSite == null) return;
        // Each call site registers once per key, from its constructor, so only
        // an immediately repeated registration can be a duplicate. Scanning
        // the whole list made instantiating closures quadratic.
        if (!sites.isEmpty() && sites.get(sites.size() - 1).get() == callSite) return;
        int size = sites.size();
        if (size >= 64 && (size & (size - 1)) == 0) {
            // Drop observers whose optree was collected; at power-of-two sizes
            // this keeps registration amortized constant time.
            sites.removeIf(reference -> reference.get() == null);
        }
        sites.add(new WeakReference<>(callSite));
    }

    synchronized int unregisterCompiledDirectCallSite(CompiledDirectCallSite callSite) {
        return compiledDirectCallSites.unregister(callSite);
    }

    synchronized CompiledDirectCallSite findCompiledDirectCallSite(String key, int siteIndex) {
        return compiledDirectCallSites.latest(key, siteIndex);
    }

    synchronized List<CompiledDirectCallSite> findCompiledDirectCallSites(
            String key, int siteIndex) {
        return compiledDirectCallSites.matching(key, siteIndex);
    }

    synchronized List<CompiledDirectCallSite> liveCompiledDirectCallSites(String key) {
        return compiledDirectCallSites.visibleObservers(key);
    }

    void notifyCompiledDirectCallSites(
            String key, RuntimeScalar previous, RuntimeScalar replacement) {
        if (key == null) return;
        for (CompiledDirectCallSite site : liveCompiledDirectCallSites(key)) {
            site.visibleCodeSlotChanged(previous, replacement);
        }
    }

    Map<String, Integer> localizedCodeRefDepth() {
        return localizedCodeRefDepth;
    }

    IdentityHashMap<RuntimeScalar, ArrayList<String>> displacedLocalizedCodeRefs() {
        return displacedLocalizedCodeRefs;
    }

    Map<String, RuntimeGlob> ioSlots() {
        return ioSlots;
    }

    Map<String, PerlOwnerSlot> packageIoGlobOwnerSlots() {
        return packageIoGlobOwnerSlots;
    }

    void rebuildPackageIoGlobOwnerSlots() {
        releasePackageIoGlobOwnerSlots();
        for (Map.Entry<String, RuntimeGlob> entry : ioSlots.entrySet()) {
            RuntimeGlob glob = entry.getValue();
            if (glob == null || hiddenIoSlotsAfterStashDelete.contains(entry.getKey())) continue;
            PerlOwnerSlot ownerSlot = new PerlOwnerSlot(PerlOwnerSlot.Kind.PACKAGE_GLOB_SLOT);
            ownerSlot.acquirePackageGlobIdentity(glob);
            packageIoGlobOwnerSlots.put(entry.getKey(), ownerSlot);
        }
    }

    void releasePackageIoGlobOwnerSlots() {
        for (PerlOwnerSlot ownerSlot : packageIoGlobOwnerSlots.values()) {
            ownerSlot.release();
        }
        packageIoGlobOwnerSlots.clear();
    }

    Map<String, RuntimeFormat> formatSlots() {
        return formatSlots;
    }

    void updatePackageFormatOwner(String key, RuntimeFormat format) {
        if (format == null) {
            PerlOwnerSlot previous = packageFormatOwnerSlots.remove(key);
            if (previous != null) previous.release();
            return;
        }
        PerlOwnerSlot owner = packageFormatOwnerSlots.computeIfAbsent(key,
                ignored -> new PerlOwnerSlot(PerlOwnerSlot.Kind.PACKAGE_FORMAT_SLOT));
        owner.acquirePackageFormatIdentity(format);
    }

    void releasePackageFormatOwnerSlots() {
        var owners = new ArrayList<>(packageFormatOwnerSlots.values());
        packageFormatOwnerSlots.clear();
        for (PerlOwnerSlot owner : owners) owner.release();
    }

    Set<String> hiddenIoSlotsAfterStashDelete() {
        return hiddenIoSlotsAfterStashDelete;
    }

    Set<String> anonymousStashPackages() {
        return anonymousStashPackages;
    }

    Set<String> freedStashPackages() {
        return freedStashPackages;
    }

    Map<String, String> stashAliases() {
        return stashAliases;
    }

    Map<String, String> resolvedStashAliases() {
        return resolvedStashAliases;
    }

    GlobAliasTable globAliases() {
        return globAliases;
    }

    java.util.Set<String> assumedCodeGlobs() {
        return assumedCodeGlobs;
    }

    Map<String, List<HashSpecialVariable.StashEntryName>> stashEntryCache() {
        return stashEntryCache;
    }

    Map<String, ScalarPin> attachedScalarPins() {
        return attachedScalarPins;
    }

    RuntimeScalar warningScopeScalar() {
        RuntimeScalar scalar = warningScopeScalar;
        if (scalar == null) {
            scalar = GlobalVariable.getGlobalVariable(GlobalContext.WARNING_SCOPE);
            warningScopeScalar = scalar;
        }
        return scalar;
    }

    Map<String, Boolean> packageExistsCache() {
        return packageExistsCache;
    }

    Set<String> declaredGlobalVariables() {
        return declaredGlobalVariables;
    }

    Set<String> declaredGlobalArrays() {
        return declaredGlobalArrays;
    }

    Set<String> declaredGlobalHashes() {
        return declaredGlobalHashes;
    }

    Set<String> implicitArraySlots() {
        return implicitArraySlots;
    }

    Set<String> implicitHashSlots() {
        return implicitHashSlots;
    }

    /** Perl 5.38+ class declarations owned by this runtime. */
    public Set<String> classNames() {
        return classNames;
    }



    /** Field declarations keyed by their owning Perl class. */
    public Map<String, Set<String>> classFields() {
        return classFields;
    }

    /** Constructor parameter names keyed by their declaring Perl class. */
    public Map<String, Set<String>> classParameters() {
        return classParameters;
    }

    /** Classes that reject constructor parameters not declared by fields or ADJUST. */
    public Set<String> strictParameterClasses() {
        return strictParameterClasses;
    }

    /** Classes explicitly declared with {@code :repr(HASH)}. */
    public Set<String> hashRepresentationClasses() {
        return hashRepresentationClasses;
    }

    /** Classes explicitly declared with {@code :repr(keys)}. */
    public Set<String> keyRepresentationClasses() {
        return keyRepresentationClasses;
    }

    /** Classes with a user-defined {@code BUILDARGS} method. */
    public Set<String> buildArgsClasses() {
        return buildArgsClasses;
    }

    /** Parent declarations used by the class-field parser. */
    public Map<String, String> classParents() {
        return classParents;
    }

    /** Classes whose {@code new} method is synthesized from their field declarations. */
    public Set<String> generatedClassConstructors() {
        return generatedClassConstructors;
    }

    /** Package versions visible to later compilation units in this runtime. */
    public Map<String, String> packageVersions() {
        return packageVersions;
    }

    CustomClassLoader generatedClassLoader() {
        return generatedClassLoader;
    }

    void generatedClassLoader(CustomClassLoader loader) {
        generatedClassLoader = loader;
    }

    long cachedStashEnumerationVersion() {
        return cachedStashEnumerationVersion;
    }

    void cachedStashEnumerationVersion(long version) {
        cachedStashEnumerationVersion = version;
    }

    synchronized int registerCompiledCodeRef(RuntimeScalar ref) {
        int id = nextCompiledCodeRefId++;
        if (ref != null) ref.retainCodeSlotBinding();
        compiledCodeRefs.put(id, ref);
        return id;
    }

    long stashEnumerationVersion() {
        return stashEnumerationVersion;
    }

    void invalidateStashEnumeration() {
        stashEnumerationVersion++;
    }

    private java.util.Set<String> overloadOperatorPackages;
    private long overloadOperatorPackagesVersion;

    /**
     * Whether {@code packageName} was found to have no direct symbols since the
     * last change to the global symbol key sets. New keys advance
     * {@link #stashEnumerationVersion}, which invalidates every recorded absence.
     */
    boolean isKnownAbsentPackage(String packageName) {
        return absentPackagesVersion == stashEnumerationVersion
                && absentPackages.contains(packageName);
    }

    void recordAbsentPackage(String packageName) {
        if (absentPackagesVersion != stashEnumerationVersion) {
            absentPackages.clear();
            absentPackagesVersion = stashEnumerationVersion;
        }
        absentPackages.add(packageName);
    }

    void clearAbsentPackages() {
        absentPackages.clear();
    }

    /**
     * Packages with at least one code-slot key of the form {@code Pkg::(op}
     * other than the {@code ((} and {@code ()} markers. Every change to the
     * code-ref key set advances {@link #stashEnumerationVersion}, so the index
     * is rebuilt only after such a change.
     */
    java.util.Set<String> overloadOperatorPackages() {
        java.util.Set<String> packages = overloadOperatorPackages;
        if (packages != null && overloadOperatorPackagesVersion == stashEnumerationVersion) {
            return packages;
        }
        packages = new java.util.HashSet<>();
        for (String key : codeRefs().keySet()) {
            addOverloadOperatorPackages(packages, key);
        }
        overloadOperatorPackages = packages;
        overloadOperatorPackagesVersion = stashEnumerationVersion;
        return packages;
    }

    /**
     * Keep the overload-operator index current across one code-ref key
     * insertion, so that defining subroutines does not force a full rebuild.
     * Call immediately after the insertion advanced the enumeration version.
     */
    void noteCodeRefKeyAdded(String key) {
        java.util.Set<String> packages = overloadOperatorPackages;
        if (packages != null && overloadOperatorPackagesVersion == stashEnumerationVersion - 1) {
            addOverloadOperatorPackages(packages, key);
            overloadOperatorPackagesVersion = stashEnumerationVersion;
        }
    }

    private static void addOverloadOperatorPackages(java.util.Set<String> packages, String key) {
        if (key == null) return;
        for (int i = key.indexOf("::("); i >= 0; i = key.indexOf("::(", i + 1)) {
            String op = key.substring(i + 2);
            if (!"((".equals(op) && !"()".equals(op)) {
                packages.add(key.substring(0, i));
            }
        }
    }

    long codeRefVersion() {
        return codeRefVersion;
    }

    void noteCodeRefMutation() {
        codeRefVersion++;
    }

    /** Return whether this runtime already installed its core globals. */
    public boolean coreGlobalsInitialized() {
        return coreGlobalsInitialized;
    }

    /** Record that this runtime installed its core globals. */
    public void markCoreGlobalsInitialized() {
        coreGlobalsInitialized = true;
    }

    /** Make the next top-level compilation initialize this runtime again. */
    public void resetCoreGlobalsInitialization() {
        coreGlobalsInitialized = false;
    }

    void clearCoreValues() {
        scalarValues.clear();
        for (PerlOwnerSlot ownerSlot : packageScalarOwnerSlots.values()) {
            RuntimeScalar scalar = ownerSlot.referent() instanceof RuntimeScalar value
                    ? value : null;
            ownerSlot.release();
            if (scalar != null) {
                scalar.refreshUntrackedReferenceOwner();
                WeakRefRegistry.onStrongOwnerSlotReleased(scalar);
            }
        }
        packageScalarOwnerSlots.clear();
        releasePackageAggregateOwnerSlots(packageArrayOwnerSlots, true);
        releasePackageAggregateOwnerSlots(packageHashOwnerSlots, true);
        invalidateScalarBindingCache();
        arrayValues.clear();
        hashValues.clear();
        foreachScalarAliases.clear();
        temporaryScalarAliases.clear();
        coreGlobalsInitialized = false;
        invalidateStashEnumeration();
    }

    void clearCodeValues() {
        importedSubs.clear();
        subsPragmaDeclarations.clear();
        operatorOverrideGlobs.clear();
        explicitGlobAssignments.clear();
        inheritedStashCodeAliases.clear();
        codeRefs.clear();
        pseudoConstants.clear();
        for (RuntimeScalar owner : pseudoConstantOwners.values()) {
            if (owner != null) {
                owner.set(RuntimeScalarCache.scalarUndef);
            }
        }
        pseudoConstantOwners.clear();
        for (RuntimeScalar compact : compactStashValues.values()) {
            if (compact != null) {
                compact.set(RuntimeScalarCache.scalarUndef);
            }
        }
        compactStashValues.clear();
        for (RuntimeScalar owner : compactStashOwners.values()) {
            if (owner != null) {
                owner.set(RuntimeScalarCache.scalarUndef);
            }
        }
        compactStashOwners.clear();
        for (RuntimeScalar slot : pinnedCodeRefs.values()) {
            if (slot != null) slot.releaseCodeSlotBinding();
        }
        pinnedCodeRefs.clear();
        deletedCodeRefPins.clear();
        for (RuntimeScalar slot : compiledCodeRefs.values()) {
            if (slot != null) slot.releaseCodeSlotBinding();
        }
        compiledCodeRefs.clear();
        compiledDirectCallSites.clear();
        for (Map.Entry<RuntimeScalar, ArrayList<String>> entry : displacedLocalizedCodeRefs.entrySet()) {
            RuntimeScalar slot = entry.getKey();
            ArrayList<String> bindings = entry.getValue();
            if (slot == null || bindings == null) continue;
            for (int i = 0; i < bindings.size(); i++) slot.releaseCodeSlotBinding();
        }
        localizedCodeRefDepth.clear();
        displacedLocalizedCodeRefs.clear();
        nextCompiledCodeRefId = 1;
        invalidateStashEnumeration();
    }

    void clearIoAndFormatValues() {
        releasePackageIoGlobOwnerSlots();
        ioSlots.clear();
        formatSlots.clear();
        releasePackageFormatOwnerSlots();
        hiddenIoSlotsAfterStashDelete.clear();
        anonymousStashPackages.clear();
        freedStashPackages.clear();
        invalidateStashEnumeration();
    }

    void clearGlobAndStashValues() {
        stashAliases.clear();
        invalidateScalarBindingCache();
        resolvedStashAliases.clear();
        globAliases.clear();
        assumedCodeGlobs.clear();
        stashEntryCache.clear();
        cachedStashEnumerationVersion = -1;
        invalidateStashEnumeration();
    }

    void clearDeclarationsAndPackageServices() {
        packageExistsCache.clear();
        declaredGlobalVariables.clear();
        declaredGlobalArrays.clear();
        declaredGlobalHashes.clear();
        implicitArraySlots.clear();
        implicitHashSlots.clear();
        classNames.clear();
        classFields.clear();
        classParameters.clear();
        strictParameterClasses.clear();
        hashRepresentationClasses.clear();
        keyRepresentationClasses.clear();
        buildArgsClasses.clear();
        classParents.clear();
        generatedClassConstructors.clear();
        packageVersions.clear();
        generatedClassLoader = new CustomClassLoader(GlobalVariable.class.getClassLoader());
    }

    /** Copy package-owned interpreter state through one ithread graph cloner. */
    synchronized void snapshotInto(GlobalRuntimeState target, RuntimeGraphCloner cloner) {
        cloneMap(scalarValues, target.scalarValues, cloner, RuntimeScalar.class);
        cloneMap(arrayValues, target.arrayValues, cloner, RuntimeArray.class);
        cloneMap(hashValues, target.hashValues, cloner, RuntimeHash.class);
        cloneMap(foreachScalarAliases, target.foreachScalarAliases, cloner, RuntimeScalar.class);
        cloneMap(temporaryScalarAliases, target.temporaryScalarAliases, cloner, RuntimeScalar.class);
        cloneMap(codeRefs, target.codeRefs, cloner, RuntimeScalar.class);
        cloner.restoreStashCodeSlotBindings(target.codeRefs.values());
        cloneMap(pseudoConstants, target.pseudoConstants, cloner, RuntimeScalar.class);
        cloneMap(pseudoConstantOwners, target.pseudoConstantOwners, cloner, RuntimeScalar.class);
        cloneMap(compactStashValues, target.compactStashValues, cloner, RuntimeScalar.class);
        cloneMap(compactStashOwners, target.compactStashOwners, cloner, RuntimeScalar.class);
        cloneMap(pinnedCodeRefs, target.pinnedCodeRefs, cloner, RuntimeScalar.class);
        cloner.restoreCodeSlotBindings(target.pinnedCodeRefs.values());
        // Parsers register many inert glob placeholders (notably through eval).
        // Cloning all of them into every ithread makes snapshot cost quadratic
        // for regex matrices that compile thousands of evals. Only an IO slot
        // with an actual RuntimeIO is observable as an inherited filehandle;
        // undef placeholders are recreated on demand in the child.
        for (Map.Entry<String, RuntimeGlob> entry : ioSlots.entrySet()) {
            RuntimeGlob glob = entry.getValue();
            if (glob != null && glob.IO != null && glob.IO.value instanceof RuntimeIO) {
                target.ioSlots.put(entry.getKey(),
                        (RuntimeGlob) cloner.cloneValue(glob));
            }
        }
        for (Map.Entry<Integer, RuntimeScalar> entry : compiledCodeRefs.entrySet()) {
            target.compiledCodeRefs.put(entry.getKey(),
                    (RuntimeScalar) cloner.cloneValue(entry.getValue()));
        }
        cloner.restoreCodeSlotBindings(target.compiledCodeRefs.values());

        target.importedSubs.putAll(importedSubs);
        target.subsPragmaDeclarations.putAll(subsPragmaDeclarations);
        target.operatorOverrideGlobs.putAll(operatorOverrideGlobs);
        target.explicitGlobAssignments.putAll(explicitGlobAssignments);
        target.inheritedStashCodeAliases.putAll(inheritedStashCodeAliases);
        target.deletedCodeRefPins.addAll(deletedCodeRefPins);
        target.hiddenIoSlotsAfterStashDelete.addAll(hiddenIoSlotsAfterStashDelete);
        target.anonymousStashPackages.addAll(anonymousStashPackages);
        target.freedStashPackages.addAll(freedStashPackages);
        target.localizedCodeRefDepth.putAll(localizedCodeRefDepth);
        target.stashAliases.putAll(stashAliases);
        target.resolvedStashAliases.putAll(resolvedStashAliases);
        target.globAliases.putAll(globAliases);
        target.assumedCodeGlobs.addAll(assumedCodeGlobs);
        target.packageExistsCache.putAll(packageExistsCache);
        target.declaredGlobalVariables.addAll(declaredGlobalVariables);
        target.declaredGlobalArrays.addAll(declaredGlobalArrays);
        target.declaredGlobalHashes.addAll(declaredGlobalHashes);
        target.implicitArraySlots.addAll(implicitArraySlots);
        target.implicitHashSlots.addAll(implicitHashSlots);
        target.classNames.addAll(classNames);
        classFields.forEach((name, fields) -> target.classFields.put(name, new HashSet<>(fields)));
        classParameters.forEach((name, parameters) ->
                target.classParameters.put(name, new HashSet<>(parameters)));
        target.strictParameterClasses.addAll(strictParameterClasses);
        target.hashRepresentationClasses.addAll(hashRepresentationClasses);
        target.keyRepresentationClasses.addAll(keyRepresentationClasses);
        target.buildArgsClasses.addAll(buildArgsClasses);
        target.classParents.putAll(classParents);
        target.generatedClassConstructors.addAll(generatedClassConstructors);
        target.packageVersions.putAll(packageVersions);
        // Lazy named CVs may compile in the parent after this snapshot while
        // the child also compiles new code. Give every snapshot runtime its
        // own range so later parent metadata cannot collide with IDs already
        // embedded in child-generated call sites. Fresh independent runtimes
        // still begin at one and retain their isolated-ID contract.
        target.nextCompiledCodeRefId = Math.max(nextCompiledCodeRefId,
                NEXT_THREAD_COMPILED_CODE_REF_BASE.getAndAdd(
                        COMPILED_CODE_REF_RANGE_SIZE));
        target.stashEnumerationVersion = stashEnumerationVersion;
        target.codeRefVersion = codeRefVersion;
        target.coreGlobalsInitialized = coreGlobalsInitialized;
        // Class loaders, caches, and formats are child-owned/fresh. Standard
        // handles remain the child's canonical PerlRuntime globs; named IO
        // slots cross through RuntimeGraphCloner's explicit handle policies.
    }

    /** Copy CV ids registered by a named sub that was materialized after snapshot. */
    synchronized void snapshotCompiledCodeRefsInto(
            GlobalRuntimeState target, RuntimeGraphCloner cloner) {
        for (Map.Entry<Integer, RuntimeScalar> entry : compiledCodeRefs.entrySet()) {
            RuntimeScalar cloned = (RuntimeScalar) cloner.cloneValue(entry.getValue());
            RuntimeScalar existing = target.compiledCodeRefs.get(entry.getKey());
            if (existing != null && existing != cloned) {
                throw new IllegalStateException("Compiled CODE reference id collision during lazy thread clone: "
                        + entry.getKey());
            }
            target.compiledCodeRefs.put(entry.getKey(), cloned);
            if (existing == null && cloned != null) {
                cloner.restoreCodeSlotBindings(java.util.List.of(cloned));
            }
        }
        target.nextCompiledCodeRefId = Math.max(target.nextCompiledCodeRefId,
                nextCompiledCodeRefId);
    }

    private static <T extends RuntimeBase> void cloneMap(
            Map<String, T> source, Map<String, T> target,
            RuntimeGraphCloner cloner, Class<T> type) {
        for (Map.Entry<String, T> entry : source.entrySet()) {
            target.put(entry.getKey(), type.cast(cloner.cloneValue(entry.getValue())));
        }
    }
}
