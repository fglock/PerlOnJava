package org.perlonjava.frontend.semantic;

import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.parser.ParserKeywordPlugin;
import org.perlonjava.runtime.runtimetypes.FeatureFlags;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;
import org.perlonjava.runtime.runtimetypes.WarningFlags;
import org.perlonjava.runtime.perlmodule.Strict;

import java.util.*;

import static org.perlonjava.core.Configuration.getPerlVersionNoV;

/**
 * A scoped symbol table that supports nested scopes for lexical variables, package declarations, warnings, features, and strict options.
 * This class manages the state of variables, warnings, features, and strict options across different scopes, allowing for nested and isolated environments.
 */
public class ScopedSymbolTable {
    // Lexical CV declarations copied into an eval STRING parser are visible
    // for name resolution, but they do not make that eval's independently
    // compiled CV share the original lexical pad.
    private final Set<String> importedLexicalSubroutineBindings = new HashSet<>();

    // Mapping of warning and feature names to bit positions
    private static final Map<String, Integer> featureBitPositions = new HashMap<>();
    private static Map<String, String> packageVersions() {
        return PerlRuntime.current().globalState().packageVersions();
    }

    static {
        // Initialize feature bit positions
        int bitPosition = 0;
        for (String feature : FeatureFlags.getFeatureList()) {
            featureBitPositions.put(feature, bitPosition++);
        }
    }
    
    private static Map<String, Integer> warningBitPositions() {
        var state = PerlRuntime.current().compilationState;
        if (!state.warningBitPositionsInitialized) {
            synchronized (state.warningBitPositions) {
                if (!state.warningBitPositionsInitialized) {
                    int bitPosition = 0;
                    for (String warning : WarningFlags.getBuiltinWarningList()) {
                        state.warningBitPositions.put(warning, bitPosition++);
                    }
                    state.nextWarningBitPosition.set(bitPosition);
                    state.warningBitPositionsInitialized = true;
                }
            }
        }
        return state.warningBitPositions;
    }
    
    /**
     * Registers a custom warning category (used by warnings::register).
     * This adds the category to the bit position map so it can be enabled/disabled.
     *
     * @param category The name of the custom warning category.
     */
    public static void registerCustomWarningCategory(String category) {
        var state = PerlRuntime.current().compilationState;
        Map<String, Integer> positions = warningBitPositions();
        positions.computeIfAbsent(category,
                ignored -> state.nextWarningBitPosition.getAndIncrement());
    }

    /**
     * Make a newly registered category inherit an already-active {@code use warnings}.
     * The category did not exist when those lexical bitsets were created, so it
     * must be added retroactively to each active scope where {@code all} is on.
     */
    public void inheritAllWarningsForRegisteredCategory(String category) {
        Map<String, Integer> positions = warningBitPositions();
        Integer categoryBit = positions.get(category);
        Integer allBit = positions.get("all");
        if (categoryBit == null || allBit == null) {
            return;
        }
        boolean changed = false;
        for (int i = 0; i < warningFlagsStack.size(); i++) {
            BitSet disabled = warningDisabledStack.get(i);
            if (warningFlagsStack.get(i).get(allBit)
                    && !disabled.get(allBit)
                    && !disabled.get(categoryBit)) {
                warningFlagsStack.get(i).set(categoryBit);
                if (warningFatalStack.get(i).get(allBit)) {
                    warningFatalStack.get(i).set(categoryBit);
                }
                changed = true;
            }
        }
        if (changed) {
            cachedWarningBitsString = null;
        }
    }

    /** Minimal array-backed stack. Replaces the ArrayList extension to eliminate per-operation
     *  overhead (modCount, bounds check, arraycopy guard) that ArrayList carries even when
     *  removing the last element. push/pop/peek are direct array reads/writes. */
    public static final class FastStack<T> {
        private Object[] data;
        private int size;

        public FastStack() { data = new Object[2]; }

        public void push(T item) {
            if (size == data.length) data = java.util.Arrays.copyOf(data, Math.max(size * 2, 4));
            data[size++] = item;
        }

        @SuppressWarnings("unchecked")
        public T pop() {
            T item = (T) data[--size];
            data[size] = null;   // release reference for GC
            return item;
        }

        @SuppressWarnings("unchecked")
        public T peek() { return (T) data[size - 1]; }

        public int size() { return size; }
        public boolean isEmpty() { return size == 0; }

        @SuppressWarnings("unchecked")
        public T get(int i) { return (T) data[i]; }

        public void set(int i, T v) { data[i] = v; }

        public void clear() {
            // null slots so GC can reclaim contents
            java.util.Arrays.fill(data, 0, size, null);
            size = 0;
        }
    }

    // Shared empty sentinels: pushed onto warning/plugin stacks when state is all-default.
    // Any mutation path replaces the sentinel with a fresh copy first (copy-on-write).
    static final BitSet EMPTY_BITSET = new BitSet();
    static final LinkedHashMap<String, ParserKeywordPlugin> EMPTY_PLUGINS = new LinkedHashMap<>();

    /** Copy-on-write for warning BitSet stacks: replaces the sentinel with a fresh BitSet
     *  before the caller mutates it. No-op when the top is already a real (non-sentinel) BitSet. */
    private static BitSet cowBitSet(FastStack<BitSet> stack) {
        BitSet bs = stack.peek();
        if (bs == EMPTY_BITSET) {
            bs = new BitSet();
            stack.set(stack.size() - 1, bs);
        }
        return bs;
    }

    /** Copy-on-write for the parser-keyword-plugins map stack. */
    private Map<String, ParserKeywordPlugin> cowPlugins() {
        Map<String, ParserKeywordPlugin> m = parserKeywordPluginsStack.peek();
        if (m == EMPTY_PLUGINS) {
            m = new LinkedHashMap<>();
            parserKeywordPluginsStack.set(parserKeywordPluginsStack.size() - 1, m);
        }
        return m;
    }

    // Stack to manage warning categories for each scope
    public final FastStack<BitSet> warningFlagsStack = new FastStack<>();
    // Stack to track explicitly disabled warning categories (for proper $^W interaction)
    public final FastStack<BitSet> warningDisabledStack = new FastStack<>();
    // Stack to track FATAL warning categories for each scope
    public final FastStack<BitSet> warningFatalStack = new FastStack<>();
    // Stack to manage feature categories for each scope
    public final FastStack<Integer> featureFlagsStack = new FastStack<>();
    // Exact state for postderef_qq. The legacy int mask has more than 32
    // categories and can alias high bit positions modulo 32.
    private final FastStack<Boolean> postderefQqStack = new FastStack<>();
    // Exact lexical state for experimental enhanced /xx class parsing. This
    // cannot safely use the legacy 32-bit feature mask.
    private final FastStack<Boolean> enhancedXxStack = new FastStack<>();
    // Syntax::Keyword::Try provider options are lexical and must travel with
    // eval snapshots just like feature, warning, and keyword-plugin state.
    private static final int TRY_PROVIDER_ENABLED = 1;
    private static final int TRY_REQUIRE_CATCH_VARIABLE = 1 << 1;
    private static final int TRY_FORBID_FINALLY = 1 << 2;
    public final FastStack<Integer> syntaxKeywordTryOptionsStack = new FastStack<>();
    // Stack to manage strict options for each scope
    public final FastStack<Integer> strictOptionsStack = new FastStack<>();
    // Strict categories explicitly set by use/no strict. `use VERSION` enables
    // strict only where the source has not explicitly chosen otherwise.
    private final FastStack<Integer> explicitStrictOptionsStack = new FastStack<>();
    // Lexical default regex modifiers installed by `use re '/flags'`.
    // These do not fit in PerlOnJava's legacy 32-bit strict-options mask and
    // must follow the same lexical enter/exit/snapshot rules independently.
    private final FastStack<String> regexModifierStack = new FastStack<>();
    // Coarse stable re-debug categories captured lexically. Perl exposes many
    // engine-specific named flags; the frontend preserves their compile versus
    // execute ownership without baking a particular engine's bit layout into
    // the AST.
    private final FastStack<Integer> regexDebugFlagsStack = new FastStack<>();
    /** True when this compilation unit explicitly invoked re->import/unimport. */
    private boolean lexicalRegexPragmaChanged;
    // `use VERSION` is lexical: declaration and warning state resets for an
    // inner block and is restored when that block exits.
    private final FastStack<String> useVersionStack = new FastStack<>();
    /** Lexically scoped parser keywords installed by compile-time modules. */
    private final FastStack<Map<String, ParserKeywordPlugin>> parserKeywordPluginsStack = new FastStack<>();
    /** Lexically scoped autobox mappings captured on method-call AST nodes. */
    private final FastStack<Map<String, List<String>>> autoboxBindingsStack = new FastStack<>();
    // A stack to manage nested scopes of symbol tables.
    private final FastStack<SymbolTable> symbolTableStack = new FastStack<>();
    private final FastStack<PackageInfo> packageStack = new FastStack<>();
    // Stack to manage nested subroutine names for error messages
    private final FastStack<String> subroutineStack = new FastStack<>();
    // Stack to track whether we are inside a subroutine body (named or anonymous)
    private final FastStack<Boolean> inSubroutineBodyStack = new FastStack<>();
    // Cache for the getAllVisibleVariables method
    private Map<Integer, SymbolTable.SymbolEntry> visibleVariablesCache;
    // Caches for registry methods; cleared together with visibleVariablesCache.
    private Map<String, Integer> visibleRegistryCache;
    private Map<String, String>  visibleOurRegistryCache;
    // Cache for getWarningBitsString(); null means stale
    private String cachedWarningBitsString;
    // Pre-built snapshot SymbolTable for fast eval STRING snapshots.
    // Volatile for visibility across threads that may share a compiled capturedSymbolTable.
    // Cleared whenever visibleVariablesCache is cleared (variable set changes).
    private volatile SymbolTable cachedSnapTable;

    /**
     * Constructs a ScopedSymbolTable.
     * Initializes the warning, feature categories, and strict options stacks with default values for the global scope.
     */
    public ScopedSymbolTable() {
        // Initialize the warning categories stack with empty warnings by default
        // This matches Perl behavior where code without explicit 'use warnings'
        // has no warning bits set. Experimental warnings will be enabled when
        // the relevant features are used (e.g., 'use feature "try"').
        // Use shared sentinels; mutation paths swap in a fresh BitSet (copy-on-write).
        warningFlagsStack.push(EMPTY_BITSET);
        warningDisabledStack.push(EMPTY_BITSET);
        warningFatalStack.push(EMPTY_BITSET);
        // Current Perl accepts `say` in a source file without an explicit
        // feature pragma, and an older `use VERSION` does not erase that
        // interpreter default. Keep the rest of PerlOnJava's legacy defaults
        // unchanged: enabling the whole current-version bundle here would also
        // disable legacy indirect syntax used by existing code. `-E` enables
        // the complete current bundle explicitly through FeatureFlags.
        int defaultFeatures = 0;
        Integer sayBit = featureBitPositions.get("say");
        if (sayBit != null) {
            defaultFeatures |= (1 << sayBit);
        }
        // This compatibility feature belongs to Perl's default bundle.  Its
        // bit must be present even when the rest of the current-version
        // bundle remains opt-in, so `no feature` can disable it lexically.
        Integer apostropheSeparatorBit = featureBitPositions.get("apostrophe_as_package_separator");
        if (apostropheSeparatorBit != null) {
            defaultFeatures |= (1 << apostropheSeparatorBit);
        }
        featureFlagsStack.push(defaultFeatures);
        postderefQqStack.push(false);
        enhancedXxStack.push(false);
        syntaxKeywordTryOptionsStack.push(0);
        // Initialize the strict options stack with 0 for the global scope
        strictOptionsStack.push(0);
        explicitStrictOptionsStack.push(0);
        regexModifierStack.push("");
        regexDebugFlagsStack.push(0);
        useVersionStack.push(null);
        parserKeywordPluginsStack.push(EMPTY_PLUGINS);
        autoboxBindingsStack.push(Map.of());
        // Initialize the package name
        packageStack.push(new PackageInfo("main", false, null));
        // Initialize the subroutine stack with empty string (no subroutine)
        subroutineStack.push("");
        // Initialize the subroutine-body flag stack (false at top level)
        inSubroutineBodyStack.push(false);
        // Initialize an empty symbol table
        symbolTableStack.push(new SymbolTable(0));
    }

    /**
     * Blank constructor used only by snapShot(). All FastStack fields are initialized
     * at declaration time (empty ArrayList); the constructor body pushes nothing, so
     * snapShot can populate each stack exactly once without redundant pop/push pairs.
     */
    private ScopedSymbolTable(boolean _snapshot) { }

    /**
     * Replace the initial (bottom) symbol table with a copy of the given template.
     * Called from BytecodeCompiler's cached eval-string path to avoid N individual
     * addVariableWithIndex calls — one HashMap copy replaces N puts + N SymbolEntry allocs.
     */
    public void useInitialTable(SymbolTable template) {
        symbolTableStack.pop();
        symbolTableStack.push(new SymbolTable(template));
    }

    public static String stringifyFeatureFlags(int featureFlags) {
        StringBuilder result = new StringBuilder();
        for (Map.Entry<String, Integer> entry : featureBitPositions.entrySet()) {
            String featureName = entry.getKey();
            int bitPosition = entry.getValue();
            if ((featureFlags & (1 << bitPosition)) != 0) {
                if (!result.isEmpty()) {
                    result.append(", ");
                }
                result.append(featureName);
            }
        }
        return result.toString();
    }

    public static String stringifyWarningFlags(BitSet warningFlags) {
        StringBuilder result = new StringBuilder();
        for (Map.Entry<String, Integer> entry : warningBitPositions().entrySet()) {
            String warningName = entry.getKey();
            int bitPosition = entry.getValue();
            if (bitPosition >= 0 && warningFlags.get(bitPosition)) {
                if (!result.isEmpty()) {
                    result.append(", ");
                }
                result.append(warningName);
            }
        }
        return result.toString();
    }

    /**
     * Clears all package versions. Called during global initialization.
     */
    public static void clearPackageVersions() {
        packageVersions().clear();
    }

    /**
     * Enters a new scope by pushing a new SymbolTable onto the stack.
     * Copies the current state of warnings, features, and strict options to the new scope.
     *
     * @return The index representing the starting point of the new scope.
     */
    public int enterScope() {
        clearVisibleVariablesCache();
        cachedWarningBitsString = null;

        // Push a new SymbolTable onto the stack and set its index
        symbolTableStack.push(new SymbolTable(symbolTableStack.peek().index));
        // Push a copy of the current package name onto the stack
        packageStack.push(packageStack.peek());
        // Push a copy of the current subroutine name onto the stack
        subroutineStack.push(subroutineStack.peek());
        // Push a copy of the current subroutine-body flag onto the stack
        inSubroutineBodyStack.push(inSubroutineBodyStack.peek());
        // Push a copy of the current warning categories map onto the stack.
        // Empty BitSets share the EMPTY_BITSET sentinel (copy-on-write on first mutation).
        BitSet curWarnings = warningFlagsStack.peek();
        warningFlagsStack.push(curWarnings.isEmpty() ? EMPTY_BITSET : (BitSet) curWarnings.clone());
        BitSet curDisabled = warningDisabledStack.peek();
        warningDisabledStack.push(curDisabled.isEmpty() ? EMPTY_BITSET : (BitSet) curDisabled.clone());
        BitSet curFatal = warningFatalStack.peek();
        warningFatalStack.push(curFatal.isEmpty() ? EMPTY_BITSET : (BitSet) curFatal.clone());
        // Push a copy of the current feature categories map onto the stack
        featureFlagsStack.push(featureFlagsStack.peek());
        postderefQqStack.push(postderefQqStack.peek());
        enhancedXxStack.push(enhancedXxStack.peek());
        syntaxKeywordTryOptionsStack.push(syntaxKeywordTryOptionsStack.peek());
        // Push a copy of the current strict options onto the stack
        strictOptionsStack.push(strictOptionsStack.peek());
        explicitStrictOptionsStack.push(explicitStrictOptionsStack.peek());
        regexModifierStack.push(regexModifierStack.peek());
        regexDebugFlagsStack.push(regexDebugFlagsStack.peek());
        useVersionStack.push(null);
        Map<String, ParserKeywordPlugin> curPlugins = parserKeywordPluginsStack.peek();
        parserKeywordPluginsStack.push(curPlugins.isEmpty() ? EMPTY_PLUGINS : new LinkedHashMap<>(curPlugins));
        autoboxBindingsStack.push(copyAutoboxBindings(autoboxBindingsStack.peek()));

        // Return the current size of the symbol table stack as the scope index
        return symbolTableStack.size() - 1;
    }

    /**
     * Returns the current top lexical scope index.
     */
    public int currentScopeIndex() {
        return symbolTableStack.size() - 1;
    }

    /** Adds a lexical binding to an enclosing scope without changing the active scope. */
    public int addVariableInScope(int scopeIndex, String name, String variableDeclType, OperatorNode ast) {
        if (scopeIndex < 0 || scopeIndex >= symbolTableStack.size()) {
            throw new IllegalArgumentException("Invalid lexical scope index: " + scopeIndex);
        }
        clearVisibleVariablesCache();
        SymbolTable scope = symbolTableStack.get(scopeIndex);
        return scope.addVariable(name, variableDeclType,
                packageStack.get(scopeIndex).packageName(), ast);
    }

    /**
     * Exits the current scope by popping the top SymbolTable from the stack.
     * Also removes the top state of warnings, features, and strict options.
     * <p>
     * The child scope's local variable index is propagated to the parent scope
     * to prevent slot reuse across conditional branches. Without this, the JVM
     * verifier can fail with VerifyError when the same slot holds different types
     * (e.g., int vs reference, or RuntimeScalar vs RegexState) in different branches,
     * causing ASM's COMPUTE_FRAMES to merge them as Top or java/lang/Object.
     *
     * @param scopeIndex The index representing the starting point of the scope to exit.
     */
    public void exitScope(int scopeIndex) {
        clearVisibleVariablesCache();
        cachedWarningBitsString = null;
        // Capture the child scope's max local variable index before popping
        int childIndex = symbolTableStack.peek().index;
        // Pop entries from the stacks until reaching the specified scope index
        while (symbolTableStack.size() > scopeIndex) {
            symbolTableStack.pop();
            packageStack.pop();
            subroutineStack.pop();
            inSubroutineBodyStack.pop();
            warningFlagsStack.pop();
            warningDisabledStack.pop();
            warningFatalStack.pop();
            featureFlagsStack.pop();
            postderefQqStack.pop();
            enhancedXxStack.pop();
            syntaxKeywordTryOptionsStack.pop();
            strictOptionsStack.pop();
            explicitStrictOptionsStack.pop();
            regexModifierStack.pop();
            regexDebugFlagsStack.pop();
            useVersionStack.pop();
            parserKeywordPluginsStack.pop();
            autoboxBindingsStack.pop();
        }
        // Propagate the child scope's index to the parent to prevent slot reuse.
        // This ensures that local variable slots allocated inside conditional branches
        // (e.g., if/else blocks) are not reused in subsequent code, avoiding type
        // conflicts at JVM branch merge points.
        if (symbolTableStack.peek().index < childIndex) {
            symbolTableStack.peek().index = childIndex;
        }
    }

    public String getUseVersion() {
        return useVersionStack.peek();
    }

    public void setUseVersion(String version) {
        useVersionStack.set(useVersionStack.size() - 1, version);
    }

    public void setSyntaxKeywordTryOptions(
            boolean providerEnabled, boolean requireCatchVariable, boolean forbidFinally) {
        int flags = providerEnabled ? TRY_PROVIDER_ENABLED : 0;
        if (providerEnabled && requireCatchVariable) {
            flags |= TRY_REQUIRE_CATCH_VARIABLE;
        }
        if (providerEnabled && forbidFinally) {
            flags |= TRY_FORBID_FINALLY;
        }
        syntaxKeywordTryOptionsStack.set(syntaxKeywordTryOptionsStack.size() - 1, flags);
    }

    public int getSyntaxKeywordTryOptionsMask() {
        return syntaxKeywordTryOptionsStack.peek();
    }

    public void setSyntaxKeywordTryOptionsMask(int flags) {
        syntaxKeywordTryOptionsStack.set(syntaxKeywordTryOptionsStack.size() - 1, flags);
    }

    public boolean syntaxKeywordTryAllowsUnboundCatch() {
        int flags = syntaxKeywordTryOptionsStack.peek();
        return (flags & TRY_PROVIDER_ENABLED) != 0
                && (flags & TRY_REQUIRE_CATCH_VARIABLE) == 0;
    }

    public boolean syntaxKeywordTryRequiresCatchVariable() {
        return (syntaxKeywordTryOptionsStack.peek() & TRY_REQUIRE_CATCH_VARIABLE) != 0;
    }

    public boolean syntaxKeywordTryAllowsFinally() {
        return (syntaxKeywordTryOptionsStack.peek() & TRY_FORBID_FINALLY) == 0;
    }

    public void registerParserKeywordPlugin(String keyword, ParserKeywordPlugin plugin) {
        cowPlugins().put(keyword, plugin);
    }

    public void removeParserKeywordPlugin(String keyword) {
        Map<String, ParserKeywordPlugin> m = parserKeywordPluginsStack.peek();
        if (m != EMPTY_PLUGINS) {
            m.remove(keyword);
        }
    }

    public ParserKeywordPlugin getParserKeywordPlugin(String keyword) {
        return parserKeywordPluginsStack.peek().get(keyword);
    }

    public Map<String, ParserKeywordPlugin> getVisibleParserKeywordPlugins() {
        return new LinkedHashMap<>(parserKeywordPluginsStack.peek());
    }

    public void copyParserKeywordPluginsFrom(ScopedSymbolTable source) {
        parserKeywordPluginsStack.set(parserKeywordPluginsStack.size() - 1,
                source.getVisibleParserKeywordPlugins());
    }

    /**
     * Returns the JVM local variable slot indices for all {@code my} variables
     * declared in the scopes being exited (from the current top of the symbol
     * table stack down to {@code scopeIndex}).
     * <p>
     * Used by the JVM bytecode emitter to null out local variable slots at
     * scope exit, enabling GC to collect objects (like anonymous filehandle
     * globs) that are no longer accessible from Perl code but would otherwise
     * be held alive by the JVM stack frame.
     *
     * @param scopeIndex The scope boundary (inclusive lower bound)
     * @return list of local variable slot indices to null
     */
    public java.util.List<Integer> getMyVariableIndicesInScope(int scopeIndex) {
        java.util.List<Integer> indices = new java.util.ArrayList<>();
        for (int i = symbolTableStack.size() - 1; i >= scopeIndex; i--) {
            for (SymbolTable.SymbolEntry entry : symbolTableStack.get(i).variableIndex.values()) {
                if ("my".equals(entry.decl())) {
                    indices.add(entry.index());
                }
            }
        }
        return indices;
    }

    /**
     * Returns the JVM local slot indices for hash ({@code %}) {@code my}
     * variables declared in or after the given scope. Used by scope-exit
     * cleanup to defer refCount decrements for blessed objects stored in hashes.
     */
    public java.util.List<Integer> getMyHashIndicesInScope(int scopeIndex) {
        java.util.List<Integer> indices = new java.util.ArrayList<>();
        for (int i = symbolTableStack.size() - 1; i >= scopeIndex; i--) {
            for (SymbolTable.SymbolEntry entry : symbolTableStack.get(i).variableIndex.values()) {
                if ("my".equals(entry.decl()) && entry.name() != null && entry.name().startsWith("%")) {
                    indices.add(entry.index());
                }
            }
        }
        // Perl destroys lexical hashes in reverse declaration order. The
        // symbol maps are HashMaps, so their iteration order cannot define
        // observable DESTROY ordering. Pad indices increase with declaration
        // order and remain unique across the active scope chain.
        indices.sort(java.util.Comparator.reverseOrder());
        return indices;
    }

    /**
     * Returns the JVM local slot indices for array ({@code @}) {@code my}
     * variables declared in or after the given scope. Used by scope-exit
     * cleanup to defer refCount decrements for blessed objects stored in arrays.
     */
    public java.util.List<Integer> getMyArrayIndicesInScope(int scopeIndex) {
        java.util.List<Integer> indices = new java.util.ArrayList<>();
        for (int i = symbolTableStack.size() - 1; i >= scopeIndex; i--) {
            for (SymbolTable.SymbolEntry entry : symbolTableStack.get(i).variableIndex.values()) {
                if ("my".equals(entry.decl()) && entry.name() != null && entry.name().startsWith("@")) {
                    indices.add(entry.index());
                }
            }
        }
        // Native Perl clears lexical arrays in declaration order.
        indices.sort(java.util.Comparator.naturalOrder());
        return indices;
    }

    /**
     * Returns the JVM local slot indices for scalar ({@code $}) {@code my}
     * variables declared in or after the given scope. Used by
     * {@link org.perlonjava.backend.jvm.EmitStatement#emitScopeExitNullStores}
     * to call {@link RuntimeScalar#scopeExitCleanup} for eager fd recycling.
     *
     * @param scopeIndex The scope boundary (inclusive lower bound)
     * @return list of scalar variable slot indices
     */
    public java.util.List<Integer> getMyScalarIndicesInScope(int scopeIndex) {
        java.util.List<Integer> indices = new java.util.ArrayList<>();
        for (int i = symbolTableStack.size() - 1; i >= scopeIndex; i--) {
            for (SymbolTable.SymbolEntry entry : symbolTableStack.get(i).variableIndex.values()) {
                if ("my".equals(entry.decl()) && entry.name() != null && entry.name().startsWith("$")) {
                    indices.add(entry.index());
                }
            }
        }
        // DESTROY order is observable; scalar pads leave scope in reverse
        // declaration order, independent of HashMap iteration order.
        indices.sort(java.util.Comparator.reverseOrder());
        return indices;
    }

    /** Scalar lexical pad names and registers that leave a scope together. */
    public java.util.Map<Integer, String> getMyScalarNamesInScope(int scopeIndex) {
        java.util.Map<Integer, String> names = new java.util.LinkedHashMap<>();
        for (int i = symbolTableStack.size() - 1; i >= scopeIndex; i--) {
            for (SymbolTable.SymbolEntry entry : symbolTableStack.get(i).variableIndex.values()) {
                if ("my".equals(entry.decl()) && entry.name() != null && entry.name().startsWith("$")) {
                    names.putIfAbsent(entry.index(), entry.name());
                }
            }
        }
        return names;
    }

    /**
     * Returns true if we are currently parsing inside a subroutine body (named or anonymous).
     */
    public boolean isInSubroutineBody() {
        return inSubroutineBodyStack.peek();
    }

    /**
     * Sets whether we are currently parsing inside a subroutine body (named or anonymous).
     */
    public void setInSubroutineBody(boolean inSubroutineBody) {
        inSubroutineBodyStack.pop();
        inSubroutineBodyStack.push(inSubroutineBody);
    }

    /**
     * Enables a strict option in the current scope.
     *
     * @param option The bitmask of the strict option to enable.
     */
    public void enableStrictOption(int option) {
        strictOptionsStack.push(strictOptionsStack.pop() | option);
    }

    /** Enable strict categories selected by a version declaration, unless an
     * explicit use/no strict declaration has already chosen their state. */
    public void enableStrictOptionUnlessExplicit(int option) {
        int implicitOptions = option & ~explicitStrictOptionsStack.peek();
        enableStrictOption(implicitOptions);
    }

    /** Record that a strict pragma, rather than a version default, chose these
     * categories in the current lexical scope. */
    public void markStrictOptionExplicit(int option) {
        explicitStrictOptionsStack.push(explicitStrictOptionsStack.pop() | option);
    }

    /**
     * Disables a strict option in the current scope.
     *
     * @param option The bitmask of the strict option to disable.
     */
    public void disableStrictOption(int option) {
        strictOptionsStack.push(strictOptionsStack.pop() & ~option);
    }

    /**
     * Sets the strict options directly (used by $^H assignment).
     *
     * @param options The new strict options bitmask.
     */
    public void setStrictOptions(int options) {
        strictOptionsStack.pop();
        strictOptionsStack.push(options);
    }

    /**
     * Propagates strict options to ALL levels of the stack.
     * Used by BEGIN block $^H propagation — compile-time hint changes
     * must persist across scope exits within the same compilation unit.
     *
     * @param options The new strict options bitmask.
     */
    public void propagateStrictOptionsToAllLevels(int options) {
        java.util.Deque<Integer> temp = new java.util.ArrayDeque<>();
        while (!strictOptionsStack.isEmpty()) {
            strictOptionsStack.pop();
            temp.push(options);
        }
        while (!temp.isEmpty()) {
            strictOptionsStack.push(temp.pop());
        }
    }

    /**
     * Gets the current strict options bitmask.
     *
     * @return The current strict options.
     */
    public int getStrictOptions() {
        return strictOptionsStack.peek();
    }

    /**
     * Checks if a strict option is enabled in the current scope.
     *
     * @param option The bitmask of the strict option to check.
     * @return True if the option is enabled, false otherwise.
     */
    public boolean isStrictOptionEnabled(int option) {
        return (strictOptionsStack.peek() & option) != 0;
    }

    public String getLexicalRegexModifiers() {
        return regexModifierStack.peek();
    }

    public void enableLexicalRegexModifiers(String modifiers) {
        String current = regexModifierStack.peek();
        StringBuilder merged = new StringBuilder(current);
        int requestedExtendedLevels = 0;
        for (int i = 0; i < modifiers.length(); i++) {
            char flag = modifiers.charAt(i);
            if (flag == 'x') {
                requestedExtendedLevels++;
                continue;
            }
            if (merged.indexOf(String.valueOf(flag)) < 0) {
                merged.append(flag);
            }
        }
        int currentExtendedLevels = 0;
        for (int i = 0; i < merged.length(); i++) {
            if (merged.charAt(i) == 'x') currentExtendedLevels++;
        }
        int targetExtendedLevels = Math.min(2,
                Math.max(currentExtendedLevels, requestedExtendedLevels));
        if (currentExtendedLevels < targetExtendedLevels) {
            int insertionPoint = merged.indexOf("x");
            if (insertionPoint < 0) insertionPoint = merged.length();
            else insertionPoint++;
            while (currentExtendedLevels++ < targetExtendedLevels) {
                merged.insert(insertionPoint++, 'x');
            }
        }
        regexModifierStack.set(regexModifierStack.size() - 1, merged.toString());
    }

    public void disableLexicalRegexModifiers(String modifiers) {
        String current = regexModifierStack.peek();
        int requestedExtendedLevels = 0;
        for (int i = 0; i < modifiers.length(); i++) {
            char flag = modifiers.charAt(i);
            if (flag == 'x') {
                requestedExtendedLevels++;
            } else {
                current = current.replace(String.valueOf(flag), "");
            }
        }
        int levelsToRemove = Math.min(2, requestedExtendedLevels);
        while (levelsToRemove-- > 0) {
            int index = current.lastIndexOf('x');
            if (index < 0) break;
            current = current.substring(0, index) + current.substring(index + 1);
        }
        regexModifierStack.set(regexModifierStack.size() - 1, current);
    }

    public int getLexicalRegexDebugFlags() {
        return regexDebugFlagsStack.peek();
    }

    public void setLexicalRegexDebugFlags(int flags) {
        regexDebugFlagsStack.set(regexDebugFlagsStack.size() - 1, flags);
    }

    public void disableLexicalRegexDebugFlags(int flags) {
        setLexicalRegexDebugFlags(getLexicalRegexDebugFlags() & ~flags);
    }

    /** Transfer only the public lexical re pragma state from a use-loaded module. */
    public void copyLexicalRegexPragmaFrom(ScopedSymbolTable source) {
        if (source == null || !source.lexicalRegexPragmaChanged) return;
        regexModifierStack.set(regexModifierStack.size() - 1, source.getLexicalRegexModifiers());
        regexDebugFlagsStack.set(regexDebugFlagsStack.size() - 1, source.getLexicalRegexDebugFlags());
        final int reMask = Strict.HINT_RE_ASCII | Strict.HINT_RE_UNICODE | Strict.HINT_RE_ASCII_AA
                | Strict.HINT_RE_EVAL | Strict.HINT_RE_TAINT | Strict.HINT_RE_DEBUG
                | Strict.HINT_RE_DEBUGCOLOR | Strict.HINT_RE_STRICT;
        int ours = strictOptionsStack.peek();
        strictOptionsStack.set(strictOptionsStack.size() - 1,
                (ours & ~reMask) | (source.getStrictOptions() & reMask));
    }

    public void markLexicalRegexPragmaChanged() {
        lexicalRegexPragmaChanged = true;
    }

    /**
     * Adds a variable to the current scope.
     *
     * @param name The name of the variable to add.
     * @return The index of the variable in the current scope.
     */
    public int addVariable(String name, String variableDeclType, OperatorNode ast) {
        clearVisibleVariablesCache();
        return symbolTableStack.peek().addVariable(name, variableDeclType, getCurrentPackage(), ast);
    }

    /**
     * Adds a variable to the current scope with an explicit package.
     * This is needed when copying 'our' variables to subroutine scopes,
     * where the original package must be preserved for correct global lookup.
     *
     * @param name The name of the variable to add.
     * @param variableDeclType The declaration type (my/our/state).
     * @param perlPackage The Perl package where the variable was declared.
     * @param ast The AST node for the declaration.
     * @return The index of the variable in the current scope.
     */
    public int addVariable(String name, String variableDeclType, String perlPackage, OperatorNode ast) {
        clearVisibleVariablesCache();
        return symbolTableStack.peek().addVariable(name, variableDeclType, perlPackage, ast);
    }

    public void addVariableWithIndex(String name, int index, String variableDeclType) {
        clearVisibleVariablesCache();
        symbolTableStack.peek().addVariableWithIndex(name, index, variableDeclType, getCurrentPackage());
    }

    /**
     * Overload that lets the caller specify an explicit Perl package for the
     * symbol entry. Used when seeding an eval STRING's symbol table with the
     * caller's `our` declarations: the declaring package must be preserved
     * (not overwritten with the current package) so that the lexical alias
     * remains correct even after `package Foo;` inside the eval body.
     */
    public void addVariableWithIndex(String name, int index, String variableDeclType, String perlPackage) {
        clearVisibleVariablesCache();
        symbolTableStack.peek().addVariableWithIndex(name, index, variableDeclType, perlPackage);
    }

    public void addVariableWithIndex(
            String name, int index, String variableDeclType, String perlPackage, OperatorNode ast) {
        clearVisibleVariablesCache();
        symbolTableStack.peek().addVariableWithIndex(name, index, variableDeclType, perlPackage, ast);
    }

    /**
     * Returns a name→register-index map for all variables visible from the current scope.
     * Iterates scopes directly (innermost first) without building the intermediate sorted
     * TreeMap that {@link #getAllVisibleVariables()} produces — O(N) HashMap build instead
     * of O(N log N) TreeMap build + O(N) HashMap copy.  Result is cached until any scope
     * modification invalidates it via {@link #clearVisibleVariablesCache()}.
     */
    public Map<String, Integer> getVisibleVariableRegistry() {
        if (visibleRegistryCache != null) return visibleRegistryCache;
        Map<String, Integer> registry = new HashMap<>();
        for (int i = symbolTableStack.size() - 1; i >= 0; i--) {
            for (Map.Entry<String, SymbolTable.SymbolEntry> e :
                    symbolTableStack.get(i).variableIndex.entrySet()) {
                registry.putIfAbsent(e.getKey(), e.getValue().index());
            }
        }
        visibleRegistryCache = registry;
        return registry;
    }

    /**
     * Returns a map of visible `our` variable names to their declaring package.
     * This is used by eval STRING to inherit the caller's `our` aliases so that
     * even after a `package Foo;` directive inside the eval body, references to
     * `$bar` still resolve through the outer scope's `our $bar` alias to the
     * original package (matching Perl 5 lexical-scoping semantics).
     * Iterates scopes directly without the intermediate TreeMap; result is cached.
     */
    public Map<String, String> getVisibleOurRegistry() {
        if (visibleOurRegistryCache != null) return visibleOurRegistryCache;
        Map<String, String> registry = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (int i = symbolTableStack.size() - 1; i >= 0; i--) {
            for (Map.Entry<String, SymbolTable.SymbolEntry> e :
                    symbolTableStack.get(i).variableIndex.entrySet()) {
                if (seen.add(e.getKey())) {
                    SymbolTable.SymbolEntry entry = e.getValue();
                    if ("our".equals(entry.decl()) && entry.perlPackage() != null) {
                        registry.put(e.getKey(), entry.perlPackage());
                    }
                }
            }
        }
        visibleOurRegistryCache = registry;
        return registry;
    }

    /**
     * Retrieves the index of a variable, searching from the innermost to the outermost scope.
     *
     * @param name The name of the variable to look up.
     * @return The index of the variable, or -1 if the variable is not found.
     */
    public int getVariableIndex(String name) {
        // Iterate from innermost scope to outermost
        for (int i = symbolTableStack.size() - 1; i >= 0; i--) {
            int index = symbolTableStack.get(i).getVariableIndex(name);
            if (index != -1) {
                return index;
            }
        }
        return -1;
    }

    public SymbolTable.SymbolEntry getSymbolEntry(String name) {
        // Iterate from innermost scope to outermost
        for (int i = symbolTableStack.size() - 1; i >= 0; i--) {
            SymbolTable.SymbolEntry decl = symbolTableStack.get(i).getSymbolEntry(name);
            if (decl != null) {
                return decl;
            }
        }
        return null;
    }

    /**
     * Replaces an existing symbol table entry in the current scope.
     * This is used for lexical subs where a redefinition creates a new pad entry that shadows the forward declaration.
     */
    public void replaceVariable(String name, String variableDeclType, OperatorNode ast) {
        if (!symbolTableStack.isEmpty()) {
            SymbolTable currentScope = symbolTableStack.peek();
            // Get the existing entry to preserve the index
            SymbolTable.SymbolEntry existing = currentScope.getSymbolEntry(name);
            if (existing != null) {
                // Replace with new entry using the same index
                currentScope.replaceEntry(name,
                        new SymbolTable.SymbolEntry(existing.index(), name, variableDeclType,
                                getCurrentPackage(), ast));
            } else {
                // If it doesn't exist in current scope, just add it
                currentScope.addVariable(name, variableDeclType, getCurrentPackage(), ast);
            }
            clearVisibleVariablesCache();
        }
    }

    /**
     * Preserve lexical subroutine bindings recorded at a parse site without
     * changing the caller's value-capture layout.  String eval keeps its
     * constructor parameters from the emitter scope, but direct lexical calls
     * must resolve through the parse-time lexical declarations.
     */
    public void copyLexicalSubroutineBindingsFrom(ScopedSymbolTable source) {
        copyLexicalSubroutineBindings(source.getVisibleLexicalSubroutineBindings());
    }

    public Map<String, OperatorNode> getVisibleLexicalSubroutineBindings() {
        Map<String, OperatorNode> bindings = new HashMap<>();
        for (SymbolTable.SymbolEntry entry : getAllVisibleVariables().values()) {
            if (!entry.name().startsWith("&")
                    || !("my".equals(entry.decl()) || "state".equals(entry.decl()))
                    || !(entry.ast() instanceof OperatorNode)) {
                continue;
            }
            bindings.put(entry.name(), entry.ast());
        }
        return bindings;
    }

    public void copyLexicalSubroutineBindings(Map<String, OperatorNode> bindings) {
        for (Map.Entry<String, OperatorNode> binding : bindings.entrySet()) {
            if (getSymbolEntry(binding.getKey()) == null) {
                addVariable(binding.getKey(), "my", binding.getValue());
                importedLexicalSubroutineBindings.add(binding.getKey());
            }
        }
    }

    /** True when this lexical CV name was inherited only for eval parsing. */
    public boolean isImportedLexicalSubroutineBinding(String name) {
        return importedLexicalSubroutineBindings.contains(name);
    }

    /**
     * Returns the next available variable register index across all scopes.
     * Equivalent to (highest variable register + 1), computed in O(1).
     *
     * <p>This works because:
     * - {@link #enterScope} initialises every new scope's {@code index} from its parent, so
     *   the innermost scope always starts at or above the parent's high-water mark.
     * - {@link #exitScope} propagates the child's max {@code index} back to the parent, so
     *   the current top scope always reflects every variable ever allocated.
     * - {@link SymbolTable#addVariableWithIndex} and {@link SymbolTable#addVariable} keep the
     *   scope's {@code index} = max(assigned register) + 1.
     *
     * <p>Used by {@link org.perlonjava.backend.bytecode.BytecodeCompiler#recycleTemporaryRegisters}
     * to find the reset point without scanning all visible variables.
     */
    public int getTopScopeNextIndex() {
        return symbolTableStack.peek().index;
    }

    /**
     * Clears the cache for the getAllVisibleVariables method.
     * This method should be called whenever the symbol table is modified.
     */
    public void clearVisibleVariablesCache() {
        visibleVariablesCache = null;
        visibleRegistryCache = null;
        visibleOurRegistryCache = null;
        cachedSnapTable = null;
    }

    /**
     * Retrieves the index of a variable in the current scope.
     * This method is used to track variable redeclarations in the same scope.
     *
     * @param name The name of the variable to look up.
     * @return The index of the variable, or -1 if the variable is not found in the current scope.
     */
    public int getVariableIndexInCurrentScope(String name) {
        return symbolTableStack.peek().getVariableIndex(name);
    }

    /** Returns the variable index from the immediately enclosing lexical scope. */
    public int getVariableIndexInParentScope(String name) {
        int parentScopeIndex = symbolTableStack.size() - 2;
        return parentScopeIndex < 0 ? -1 : symbolTableStack.get(parentScopeIndex).getVariableIndex(name);
    }

    /**
     * Checks if an 'our' variable was previously declared in the same package.
     * This is used to generate the "our variable redeclared" warning only when
     * the redeclaration occurs in the same package (matching Perl behavior).
     *
     * @param name The name of the variable to check.
     * @return true if the variable was previously declared with 'our' in the same package.
     */
    public boolean isOurVariableRedeclaredInSamePackage(String name) {
        String currentPackage = getCurrentPackage();
        SymbolTable.SymbolEntry entry = symbolTableStack.peek().getSymbolEntry(name);
        if (entry != null && "our".equals(entry.decl())) {
            // Check if the previous declaration was in the same package
            return currentPackage.equals(entry.perlPackage());
        }
        return false;
    }

    /**
     * Retrieves all visible variables from the current scope to the outermost scope.
     * This method is used to track closure variables.
     * The returned TreeMap is sorted by variable index.
     *
     * @return A TreeMap of variable index to variable name for all visible variables.
     */
    /**
     * Returns every entry in the active scope chain, including entries hidden
     * by a shadowing declaration, compared by identity. A later caller can
     * then tell which visible entries were declared after this point.
     */
    public Set<SymbolTable.SymbolEntry> getAllScopedEntries() {
        Set<SymbolTable.SymbolEntry> entries =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (int i = symbolTableStack.size() - 1; i >= 0; i--) {
            entries.addAll(symbolTableStack.get(i).variableIndex.values());
        }
        return entries;
    }

    public Map<Integer, SymbolTable.SymbolEntry> getAllVisibleVariables() {
        // Check if the result is already cached
        if (visibleVariablesCache != null) {
            return visibleVariablesCache;
        }

        // TreeMap to store variable indices as keys and variable names as values.
        // TreeMap is used to keep the entries sorted by the keys (variable indices).
        Map<Integer, SymbolTable.SymbolEntry> visibleVariables = new TreeMap<>();

        // HashSet to keep track of variable names that have already been added to visibleVariables.
        // This helps to avoid adding the same variable multiple times if it appears in multiple scopes.
        Set<String> seenVariables = new HashSet<>();

        // Iterate from innermost scope (top of the stack) to outermost scope (bottom of the stack).
        for (int i = symbolTableStack.size() - 1; i >= 0; i--) {
            // Retrieve the symbol table for the current scope.
            Map<String, SymbolTable.SymbolEntry> scope = symbolTableStack.get(i).variableIndex;

            // Iterate through all variables in the current scope.
            for (Map.Entry<String, SymbolTable.SymbolEntry> entry : scope.entrySet()) {
                // Check if the variable name has already been seen.
                if (!seenVariables.contains(entry.getKey())) {
                    // If not seen, add the variable's index and name to visibleVariables.
                    visibleVariables.put(entry.getValue().index(), entry.getValue());

                    // Mark the variable name as seen by adding it to seenVariables.
                    seenVariables.add(entry.getKey());
                }
            }
        }

        // Cache the result
        visibleVariablesCache = visibleVariables;

        // Return the TreeMap containing all visible variables sorted by their indices.
        return visibleVariables;
    }

    // XXX TODO cache this
    public String[] getVariableNames() {
        Map<Integer, SymbolTable.SymbolEntry> visibleVariables = this.getAllVisibleVariables();
        // Create array sized for actual variables, indexed by their slot numbers
        // We need to find the maximum slot index to properly size the array
        int maxIndex = -1;
        for (Integer index : visibleVariables.keySet()) {
            if (index > maxIndex) {
                maxIndex = index;
            }
        }
        String[] vars = new String[maxIndex + 1];
        for (Integer index : visibleVariables.keySet()) {
            vars[index] = visibleVariables.get(index).name();
        }
        return vars;
    }

    /**
     * Gets the current package scope.
     *
     * @return The name of the current package, or "main" if no package is in scope.
     */
    public String getCurrentPackage() {
        return packageStack.peek().packageName;
    }

    public boolean currentPackageIsClass() {
        return packageStack.peek().isClass;
    }

    /**
     * Sets the current package scope.
     *
     * @param packageName The name of the package to set as the current scope.
     */
    public void setCurrentPackage(String packageName, boolean isClass) {
        // Preserve existing version if the package already exists
        String existingVersion = null;
        if (!packageStack.isEmpty()) {
            PackageInfo current = packageStack.peek();
            if (current.packageName().equals(packageName)) {
                existingVersion = current.version();
            }
        }
        packageStack.pop();
        packageStack.push(new PackageInfo(packageName, isClass, existingVersion));
    }

    /**
     * Sets the version for a package.
     *
     * @param packageName The name of the package.
     * @param version     The version string.
     */
    public void setPackageVersion(String packageName, String version) {
        // Store in global map so version persists across scopes
        packageVersions().put(packageName, version);

        // Also update the current package on the stack if it matches
        if (!packageStack.isEmpty()) {
            PackageInfo current = packageStack.peek();
            if (current.packageName().equals(packageName)) {
                packageStack.pop();
                packageStack.push(new PackageInfo(packageName, current.isClass(), version));
            }
        }
    }

    /**
     * Gets the version for a package.
     *
     * @param packageName The name of the package.
     * @return The version string, or null if not set.
     */
    public String getPackageVersion(String packageName) {
        // First check the global map
        return packageVersions().get(packageName);
    }

    /**
     * Gets the current subroutine name.
     *
     * @return The name of the current subroutine, or empty string if not in a subroutine.
     */
    public String getCurrentSubroutine() {
        return subroutineStack.peek();
    }

    /**
     * Sets the current subroutine name.
     *
     * @param subroutineName The name of the subroutine to set as the current scope.
     */
    public void setCurrentSubroutine(String subroutineName) {
        subroutineStack.pop();
        subroutineStack.push(subroutineName != null ? subroutineName : "");
    }

    /**
     * Returns true when this symbol table's visible-variable set is stable (cached),
     * meaning a pre-built snapshot SymbolTable computed previously is still valid.
     */
    public boolean isSnapshotStable() {
        return visibleVariablesCache != null;
    }

    /**
     * Builds a SymbolTable pre-loaded with all currently visible variables, assigning
     * sequential indices 0, 1, 2, ... in original-index order (same as the snapShot()
     * addVariable() loop produces). The returned table may be cached by the caller and
     * passed to snapShotWithTable() to avoid repeating the iteration on each eval call.
     */
    public SymbolTable buildSnapShotTable() {
        Map<Integer, SymbolTable.SymbolEntry> visible = this.getAllVisibleVariables();
        SymbolTable table = new SymbolTable(0);
        int idx = 0;
        for (SymbolTable.SymbolEntry entry : visible.values()) {
            table.variableIndex.put(entry.name(),
                new SymbolTable.SymbolEntry(idx++, entry.name(), entry.decl(), entry.perlPackage(), entry.ast()));
        }
        table.index = idx;
        return table;
    }

    /**
     * Clones the symbol table to be used at runtime - this is used by eval-string.
     * If a pre-built SymbolTable from buildSnapShotTable() is provided, it is used
     * directly (one HashMap copy) instead of rebuilding from addVariable() calls.
     *
     * @param prebuiltTable cached SymbolTable from buildSnapShotTable(), or null
     * @return A cloned instance of ScopedSymbolTable.
     */
    public ScopedSymbolTable snapShot(SymbolTable prebuiltTable) {
        // Use the blank constructor so each stack starts empty — no default push/pop waste.
        // We push exactly one value per stack here, replacing the old pattern of
        // new ScopedSymbolTable() (pushes defaults) + enterScope() (pushes copies) +
        // 11 × pop()+push() to replace those copies with the parent's actual values.
        ScopedSymbolTable st = new ScopedSymbolTable(true);

        // Symbol table: copy from prebuilt (fast) or rebuild from visible vars (slow).
        if (prebuiltTable != null) {
            st.symbolTableStack.push(new SymbolTable(prebuiltTable));
        } else {
            // Clone visible variables (preserve the original `perlPackage` for
            // `our` entries — otherwise eval STRING compiled against this snapshot
            // would lose the caller's `our` aliases and resolve names against
            // whatever package is active inside the eval body).
            SymbolTable table = new SymbolTable(0);
            st.symbolTableStack.push(table);
            Map<Integer, SymbolTable.SymbolEntry> visibleVariables = this.getAllVisibleVariables();
            for (Integer index : visibleVariables.keySet()) {
                SymbolTable.SymbolEntry entry = visibleVariables.get(index);
                table.addVariable(entry.name(), entry.decl(), entry.perlPackage(), entry.ast());
            }
        }

        // Package: push parent's value directly (replaces constructor push + setCurrentPackage pop/push).
        String srcPkg = this.getCurrentPackage();
        String existingVersion = packageVersions().get(srcPkg);
        st.packageStack.push(new PackageInfo(srcPkg, this.currentPackageIsClass(), existingVersion));

        // Subroutine and body flag.
        String sub = this.getCurrentSubroutine();
        st.subroutineStack.push(sub != null ? sub : "");
        st.inSubroutineBodyStack.push(this.isInSubroutineBody());

        // Warning flags: push parent's values directly (no pop needed — stacks are empty).
        // Empty BitSets share the EMPTY_BITSET sentinel (copy-on-write on first mutation).
        BitSet wf = this.warningFlagsStack.peek();
        st.warningFlagsStack.push(wf.isEmpty() ? EMPTY_BITSET : (BitSet) wf.clone());
        BitSet wd = this.warningDisabledStack.peek();
        st.warningDisabledStack.push(wd.isEmpty() ? EMPTY_BITSET : (BitSet) wd.clone());
        BitSet wft = this.warningFatalStack.peek();
        st.warningFatalStack.push(wft.isEmpty() ? EMPTY_BITSET : (BitSet) wft.clone());

        // Feature and syntax flags.
        st.featureFlagsStack.push(this.featureFlagsStack.peek());
        st.postderefQqStack.push(this.postderefQqStack.peek());
        st.enhancedXxStack.push(this.enhancedXxStack.peek());
        st.syntaxKeywordTryOptionsStack.push(this.syntaxKeywordTryOptionsStack.peek());

        // Strict options.
        st.strictOptionsStack.push(this.strictOptionsStack.peek());
        st.explicitStrictOptionsStack.push(this.explicitStrictOptionsStack.peek());
        st.regexModifierStack.push(this.regexModifierStack.peek());
        st.regexDebugFlagsStack.push(this.regexDebugFlagsStack.peek());

        // useVersionStack: enterScope always pushed null (not the parent's version),
        // so the snapshot also starts with null at the base scope.
        st.useVersionStack.push(null);

        // Parser keyword plugins.
        Map<String, ParserKeywordPlugin> srcPlugins = this.parserKeywordPluginsStack.peek();
        st.parserKeywordPluginsStack.push(srcPlugins.isEmpty() ? EMPTY_PLUGINS : new LinkedHashMap<>(srcPlugins));
        st.autoboxBindingsStack.push(copyAutoboxBindings(this.autoboxBindingsStack.peek()));

        st.lexicalRegexPragmaChanged = this.lexicalRegexPragmaChanged;
        st.importedLexicalSubroutineBindings.addAll(this.importedLexicalSubroutineBindings);

        return st;
    }

    private static Map<String, List<String>> copyAutoboxBindings(
            Map<String, List<String>> bindings) {
        if (bindings.isEmpty()) return Map.of();
        Map<String, List<String>> copy = new LinkedHashMap<>();
        bindings.forEach((type, classes) -> copy.put(type, List.copyOf(classes)));
        return copy;
    }

    /** Current lexical autobox bindings, with immutable class lists. */
    public Map<String, List<String>> getAutoboxBindings() {
        return autoboxBindingsStack.peek();
    }

    /** Replace bindings in the active lexical scope. */
    public void setAutoboxBindings(Map<String, List<String>> bindings) {
        autoboxBindingsStack.set(autoboxBindingsStack.size() - 1,
                copyAutoboxBindings(bindings));
    }

    /**
     * Convenience overload. Uses the per-site cached SymbolTable when the visible-variable
     * set is stable (isSnapshotStable()), avoiding N addVariable() calls per eval invocation.
     * Safe to call from multiple threads sharing the same capturedSymbolTable.
     */
    public ScopedSymbolTable snapShot() {
        SymbolTable prebuilt = this.cachedSnapTable; // volatile read
        if (prebuilt == null && isSnapshotStable()) {
            prebuilt = buildSnapShotTable();
            this.cachedSnapTable = prebuilt; // volatile write; benign race: both sides build identical table
        }
        return snapShot(prebuilt);
    }

    // Methods for managing warnings

    /**
     * Allocates a new JVM local variable index in the current scope.
     * This method is used to create internal variables, such as those needed
     * for tracking the dynamic variable stack state.
     *
     * @return The index of the newly allocated local variable.
     * @throws IllegalStateException if there is no current scope available for allocation.
     */
    public int allocateLocalVariable() {
        // Allocate a new index in the current scope by incrementing the index counter
        return symbolTableStack.peek().index++;
    }

    /**
     * Gets the current local variable index counter.
     *
     * @return The current index value.
     */
    public int getCurrentLocalVariableIndex() {
        return symbolTableStack.peek().index;
    }

    /**
     * Resets the local variable index counter for the current scope.
     * This is used when creating closures to ensure new local variables
     * don't overlap with uninitialized closure variable slots.
     *
     * @param newIndex The new starting index for local variable allocation.
     */
    public void resetLocalVariableIndex(int newIndex) {
        symbolTableStack.peek().index = newIndex;
    }

    /**
     * toString() method for debugging.
     *
     * @return A string representation of the ScopedSymbolTable.
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("ScopedSymbolTable {\n");

        sb.append("  stack: [\n");
        for (int i = 0; i < symbolTableStack.size(); i++) {
            sb.append("    ").append(symbolTableStack.get(i).toString()).append(",\n");
        }
        sb.append("  ],\n");

        sb.append("  packageStack: [\n");
        for (int i = 0; i < packageStack.size(); i++) {
            PackageInfo pkg = packageStack.get(i);
            sb.append("    ").append(pkg.packageName).append(" ").append(pkg.isClass).append(",\n");
        }
        sb.append("  ],\n");

        sb.append("  subroutineStack: [\n");
        for (int i = 0; i < subroutineStack.size(); i++) {
            sb.append("    \"").append(subroutineStack.get(i)).append("\",\n");
        }
        sb.append("  ],\n");

        sb.append("  warningCategories: {\n");
        BitSet warningFlags = warningFlagsStack.peek();
        for (Map.Entry<String, Integer> entry : warningBitPositions().entrySet()) {
            String warningName = entry.getKey();
            int bitPosition = entry.getValue();
            boolean isEnabled = bitPosition >= 0 && warningFlags.get(bitPosition);
            sb.append("    ").append(warningName).append(": ").append(isEnabled).append(",\n");
        }
        sb.append("  },\n");

        sb.append("  featureCategories: {\n");
        int featureFlags = featureFlagsStack.peek();
        for (Map.Entry<String, Integer> entry : featureBitPositions.entrySet()) {
            String featureName = entry.getKey();
            int bitPosition = entry.getValue();
            boolean isEnabled = (featureFlags & (1 << bitPosition)) != 0;
            sb.append("    ").append(featureName).append(": ").append(isEnabled).append(",\n");
        }
        sb.append("  }\n");

        sb.append("}");
        return sb.toString();
    }

    // Methods for managing warnings using bit positions
    public void enableWarningCategory(String category) {
        Integer bitPosition = warningBitPositions().get(category);
        if (bitPosition != null) {
            cachedWarningBitsString = null;
            cowBitSet(warningFlagsStack).set(bitPosition);
            // clear() on EMPTY_BITSET is always a no-op (bit is already 0)
            warningFatalStack.peek().clear(bitPosition);
            warningDisabledStack.peek().clear(bitPosition);
        }
    }

    public void disableWarningCategory(String category) {
        Integer bitPosition = warningBitPositions().get(category);
        if (bitPosition != null) {
            cachedWarningBitsString = null;
            // clear() on EMPTY_BITSET is always a no-op (bit is already 0)
            warningFlagsStack.peek().clear(bitPosition);
            warningFatalStack.peek().clear(bitPosition);
            cowBitSet(warningDisabledStack).set(bitPosition);
        }
    }

    public boolean isWarningCategoryEnabled(String category) {
        if (WarningFlags.areWarningsForcedOff()) {
            return false;
        }
        if (WarningFlags.areWarningsForcedOn()) {
            return true;
        }
        Integer bitPosition = warningBitPositions().get(category);
        return bitPosition != null && warningFlagsStack.peek().get(bitPosition);
    }

    /**
     * Checks if a warning category was explicitly disabled via 'no warnings'.
     * This is used to determine if $^W should be overridden.
     */
    public boolean isWarningCategoryDisabled(String category) {
        Integer bitPosition = warningBitPositions().get(category);
        return bitPosition != null && warningDisabledStack.peek().get(bitPosition);
    }

    public Set<String> getDisabledWarningCategories() {
        BitSet disabled = warningDisabledStack.peek();
        if (disabled.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> categories = new HashSet<>();
        for (Map.Entry<String, Integer> entry : warningBitPositions().entrySet()) {
            int bitPosition = entry.getValue();
            if (bitPosition >= 0 && disabled.get(bitPosition)) {
                categories.add(entry.getKey());
            }
        }
        return categories;
    }

    /**
     * Enables FATAL mode for a warning category.
     * When a warning is FATAL, it throws an exception instead of printing a warning.
     */
    public void enableFatalWarningCategory(String category) {
        Integer bitPosition = warningBitPositions().get(category);
        if (bitPosition != null) {
            cachedWarningBitsString = null;
            cowBitSet(warningFatalStack).set(bitPosition);
            cowBitSet(warningFlagsStack).set(bitPosition);
            // clear() on EMPTY_BITSET is always a no-op (bit is already 0)
            warningDisabledStack.peek().clear(bitPosition);
        }
    }

    /**
     * Disables FATAL mode for a warning category (warning will be printed, not thrown).
     */
    public void disableFatalWarningCategory(String category) {
        Integer bitPosition = warningBitPositions().get(category);
        if (bitPosition != null) {
            cachedWarningBitsString = null;
            warningFatalStack.peek().clear(bitPosition);
        }
    }

    /**
     * Checks if a warning category is in FATAL mode.
     */
    public boolean isFatalWarningCategory(String category) {
        Integer bitPosition = warningBitPositions().get(category);
        return bitPosition != null && warningFatalStack.peek().get(bitPosition);
    }

    /**
     * Gets the current warning bits as a Perl 5 compatible string.
     * This is used for caller()[9] to return the compile-time warning bits.
     * Format: each category uses 2 bits - bit 0 = enabled, bit 1 = fatal.
     *
     * @return A string of bytes representing the warning bits in Perl 5 format.
     */
    /** Invalidate the warningBitsString cache. Call after direct mutation of warning stacks. */
    public void invalidateWarningBitsCache() {
        cachedWarningBitsString = null;
    }

    public String getWarningBitsString() {
        if (cachedWarningBitsString != null) {
            return cachedWarningBitsString;
        }
        Map<String, Integer> positions = warningBitPositions();
        BitSet enabled = (BitSet) warningFlagsStack.peek().clone();
        BitSet fatal = (BitSet) warningFatalStack.peek().clone();
        BitSet disabled = warningDisabledStack.peek();
        Integer allBit = positions.get("all");
        if (allBit != null && enabled.get(allBit) && !disabled.get(allBit)) {
            for (String category : WarningFlags.getCustomWarningCategories()) {
                Integer bit = positions.get(category);
                if (bit == null) continue;
                if (!disabled.get(bit)) {
                    enabled.set(bit);
                    if (fatal.get(allBit)) {
                        fatal.set(bit);
                    }
                }
            }
        }
        cachedWarningBitsString = WarningFlags.toWarningBitsString(enabled, fatal, positions);
        return cachedWarningBitsString;
    }

    // Methods for managing features using bit positions
    public void enableFeatureCategory(String feature) {
        if (isNoOpFeature(feature)) {
            return;
        }

        if (feature.equals("enhanced_xx")) {
            enhancedXxStack.pop();
            enhancedXxStack.push(true);
            enableExperimentalFeatureWarning(feature);
            return;
        }

        Integer bitPosition = featureBitPositions.get(feature);
        if (bitPosition == null) {
            throw new PerlCompilerException("Feature \"" + feature + "\" is not supported by Perl " + getPerlVersionNoV());
        } else {
            featureFlagsStack.push(featureFlagsStack.pop() | (1 << bitPosition));
            if (feature.equals("postderef_qq")) {
                postderefQqStack.pop();
                postderefQqStack.push(true);
            }
            
            // Enable the corresponding experimental warning if this is an experimental feature
            // In Perl 5, experimental warnings are ON by default for experimental features
            enableExperimentalFeatureWarning(feature);
        }
    }

    private void enableExperimentalFeatureWarning(String feature) {
        String experimentalWarning = "experimental::" + feature;
        Integer warnBitPos = warningBitPositions().get(experimentalWarning);
        if (warnBitPos != null && !warningDisabledStack.peek().get(warnBitPos)) {
            cachedWarningBitsString = null;
            cowBitSet(warningFlagsStack).set(warnBitPos);
        }
    }

    public void disableFeatureCategory(String feature) {
        if (isNoOpFeature(feature)) {
            return;
        }

        if (feature.equals("enhanced_xx")) {
            enhancedXxStack.pop();
            enhancedXxStack.push(false);
            return;
        }

        Integer bitPosition = featureBitPositions.get(feature);
        if (bitPosition == null) {
            throw new PerlCompilerException("Feature \"" + feature + "\" is not supported by Perl " + getPerlVersionNoV());
        } else {
            featureFlagsStack.push(featureFlagsStack.pop() & ~(1 << bitPosition));
            if (feature.equals("postderef_qq")) {
                postderefQqStack.pop();
                postderefQqStack.push(false);
            }
        }
    }

    public boolean isFeatureCategoryEnabled(String feature) {
        if (feature.equals("enhanced_xx")) {
            return !enhancedXxStack.isEmpty() && enhancedXxStack.peek();
        }
        if (feature.equals("postderef_qq")) {
            return !postderefQqStack.isEmpty() && postderefQqStack.peek();
        }
        if (isNoOpFeature(feature)) {
            return true;
        }

        Integer bitPosition = featureBitPositions.get(feature);
        if (bitPosition == null) {
            throw new PerlCompilerException("Feature \"" + feature + "\" is not supported by Perl " + getPerlVersionNoV());
        } else {
            return (featureFlagsStack.peek() & (1 << bitPosition)) != 0;
        }
    }

    /** Seed the independent enhanced_xx lexical state at an eval STRING boundary. */
    public void setEnhancedXxEnabled(boolean enabled) {
        enhancedXxStack.pop();
        enhancedXxStack.push(enabled);
    }

    private boolean isNoOpFeature(String feature) {
        // no-op features
        return feature.equals("postderef") || feature.equals("lexical_subs");
    }

    /**
     * Copies the flags (warnings, features, and strict options) from another ScopedSymbolTable.
     *
     * @param source The source ScopedSymbolTable from which to copy the flags.
     */
    public void copyFlagsFrom(ScopedSymbolTable source) {
        if (source == null) {
            throw new IllegalArgumentException("Source ScopedSymbolTable cannot be null.");
        }

        copyFlagsFrom(source, source.currentScopeIndex());
    }

    /**
     * Copies eval flags while keeping strict options scoped to the eval source.
     *
     * @param source The eval parse symbol table from which to copy flags.
     */
    public void copyFlagsFromPreservingStrictOptions(ScopedSymbolTable source) {
        int strictOptions = strictOptionsStack.peek();
        int explicitStrictOptions = explicitStrictOptionsStack.peek();
        copyFlagsFrom(source);
        strictOptionsStack.set(strictOptionsStack.size() - 1, strictOptions);
        explicitStrictOptionsStack.set(
                explicitStrictOptionsStack.size() - 1, explicitStrictOptions);
    }

    /**
     * Copies flags from a specific source scope depth into this table's current scope.
     *
     * BEGIN/eval execution can temporarily leave the execution symbol table inside a
     * nested scope after a caught parse error. Copying from the caller's original
     * scope depth preserves pragma changes made in that lexical block without
     * importing flags from an abandoned inner scope.
     *
     * @param source The source ScopedSymbolTable from which to copy the flags.
     * @param sourceScopeIndex The lexical scope index to copy from.
     */
    public void copyFlagsFrom(ScopedSymbolTable source, int sourceScopeIndex) {
        if (source == null) {
            throw new IllegalArgumentException("Source ScopedSymbolTable cannot be null.");
        }
        int index = Math.max(0, Math.min(sourceScopeIndex, source.warningFlagsStack.size() - 1));

        // Copy warning flags
        cachedWarningBitsString = null;
        this.warningFlagsStack.pop();
        this.warningFlagsStack.push((BitSet) source.warningFlagsStack.get(index).clone());

        // Copy disabled warnings flags
        this.warningDisabledStack.pop();
        this.warningDisabledStack.push((BitSet) source.warningDisabledStack.get(index).clone());

        // Copy fatal warnings flags
        this.warningFatalStack.pop();
        this.warningFatalStack.push((BitSet) source.warningFatalStack.get(index).clone());

        // Copy feature flags
        this.featureFlagsStack.pop();
        this.featureFlagsStack.push(source.featureFlagsStack.get(index));
        int postderefIndex = Math.max(0,
                Math.min(sourceScopeIndex, source.postderefQqStack.size() - 1));
        this.postderefQqStack.pop();
        this.postderefQqStack.push(source.postderefQqStack.get(postderefIndex));
        int enhancedXxIndex = Math.max(0,
                Math.min(sourceScopeIndex, source.enhancedXxStack.size() - 1));
        this.enhancedXxStack.pop();
        this.enhancedXxStack.push(source.enhancedXxStack.get(enhancedXxIndex));
        int tryOptionsIndex = Math.max(0,
                Math.min(sourceScopeIndex, source.syntaxKeywordTryOptionsStack.size() - 1));
        this.syntaxKeywordTryOptionsStack.pop();
        this.syntaxKeywordTryOptionsStack.push(
                source.syntaxKeywordTryOptionsStack.get(tryOptionsIndex));

        // Copy strict options
        this.strictOptionsStack.pop();
        this.strictOptionsStack.push(source.strictOptionsStack.get(index));
        this.explicitStrictOptionsStack.pop();
        this.explicitStrictOptionsStack.push(source.explicitStrictOptionsStack.get(index));
        int regexModifierIndex = Math.max(0,
                Math.min(sourceScopeIndex, source.regexModifierStack.size() - 1));
        this.regexModifierStack.pop();
        this.regexModifierStack.push(source.regexModifierStack.get(regexModifierIndex));
        int regexDebugIndex = Math.max(0,
                Math.min(sourceScopeIndex, source.regexDebugFlagsStack.size() - 1));
        this.regexDebugFlagsStack.pop();
        this.regexDebugFlagsStack.push(source.regexDebugFlagsStack.get(regexDebugIndex));
    }

    public record PackageInfo(String packageName, boolean isClass, String version) {
    }
}
