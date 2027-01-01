package org.perlonjava.runtime.operators;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.backend.bytecode.EvalStringHandler;
import org.perlonjava.core.Configuration;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.io.LayeredIOHandle;
import org.perlonjava.runtime.perlmodule.BHooksEndOfScope;
import org.perlonjava.runtime.perlmodule.Feature;
import org.perlonjava.runtime.runtimetypes.*;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.JarURLConnection;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import static org.perlonjava.runtime.runtimetypes.ExceptionFormatter.findInnermostCause;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalHash;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;

/**
 * ModuleOperators implements Perl's module loading operators: `do`, `require`, and `use`.
 *
 * <p>This class handles multiple forms of code loading:
 * <ul>
 *   <li><b>do FILE</b> - Executes a file without checking %INC</li>
 *   <li><b>do \&coderef</b> - Executes code reference as @INC filter (generator pattern)</li>
 *   <li><b>do [\&coderef, state...]</b> - @INC filter with state parameters</li>
 *   <li><b>do $filehandle</b> - Reads and executes from filehandle</li>
 *   <li><b>do [$filehandle, \&filter, state...]</b> - Filehandle with filter chain</li>
 *   <li><b>require FILE</b> - Loads module once, checks %INC, requires true value</li>
 *   <li><b>require VERSION</b> - Version checking</li>
 * </ul>
 *
 * <h2>@INC Filter Support</h2>
 * <p>When a code reference is passed to `do`, it's called repeatedly as a generator:
 * <ul>
 *   <li>Each call should populate $_ with a chunk of code</li>
 *   <li>Return 0/false to signal EOF</li>
 *   <li>Return true to continue reading</li>
 *   <li>Optional state parameters are passed as @_ (starting at $_[1])</li>
 * </ul>
 *
 * <h2>Error Handling</h2>
 * <p>Errors are stored in special variables:
 * <ul>
 *   <li><b>$@</b> - Compilation/execution errors</li>
 *   <li><b>$!</b> - I/O errors (file not found, permissions, etc.)</li>
 * </ul>
 *
 * @see <a href="https://perldoc.perl.org/functions/do">perldoc do</a>
 * @see <a href="https://perldoc.perl.org/functions/require">perldoc require</a>
 */
public class ModuleOperators {
    private static final Set<String> RUNTIME_OVERRIDE_MODULES = Set.of(
            "HTTP/Entity/Parser/MultiPart.pm",
            "ExtUtils/CBuilder/Base.pm",
            "Mouse/PurePerl.pm");

    /**
     * Applies a bundled PerlOnJava runtime overlay after its upstream module
     * has loaded. The overlay path mirrors the module path so installed CPAN
     * copies earlier in @INC can receive the same compatibility fixes as the
     * bundled source.
     */
    private static void applyRuntimeOverride(String fileName) {
        if (fileName == null || !fileName.endsWith(".pm")) {
            return;
        }
        String modulePath = fileName.replace('\\', '/');
        if (modulePath.startsWith("/") || modulePath.contains("../")) {
            return;
        }
        if (!RUNTIME_OVERRIDE_MODULES.contains(modulePath)) {
            return;
        }
        Set<String> activeOverrides = PerlRuntime.current().runtimeOverridesInProgress;
        if (!activeOverrides.add(modulePath)) {
            return;
        }

        String overridePath = "/lib/PerlOnJava/RuntimeOverrides/" + modulePath;
        try (InputStream overrideStream = ModuleOperators.class.getResourceAsStream(overridePath)) {
            if (overrideStream == null) {
                return;
            }
            String overrideCode = new String(
                    overrideStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            EvalStringHandler.evalString(overrideCode, new RuntimeBase[0],
                    GlobalContext.JAR_PERLLIB + "/PerlOnJava/RuntimeOverrides/" + modulePath, 1);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Unable to load bundled runtime override for " + modulePath, e);
        } finally {
            activeOverrides.remove(modulePath);
        }
    }

    private record CachedTiedIncEntry(RuntimeScalar tiedScalar, RuntimeScalar value) { }

    /** Entries actually consulted by the current require search, in order. */
    private static final ThreadLocal<List<String>> INC_ENTRIES_CHECKED =
            ThreadLocal.withInitial(ArrayList::new);
    private static final ThreadLocal<Set<Object>> ACTIVE_INC_HOOKS =
            ThreadLocal.withInitial(() -> Collections.newSetFromMap(new IdentityHashMap<>()));

    /** Explicit returns compiled under feature 'module_true' during a module load. */
    private static final ThreadLocal<ArrayDeque<boolean[]>> MODULE_TRUE_RETURNS =
            ThreadLocal.withInitial(ArrayDeque::new);

    /** Completed scope of the current thread's most recently loaded file. */
    private static final ThreadLocal<ScopedSymbolTable> LAST_LOADED_SCOPE = new ThreadLocal<>();

    /** Consume the pragma scope produced by a just-completed require. */
    public static ScopedSymbolTable takeLastLoadedScope() {
        ScopedSymbolTable scope = LAST_LOADED_SCOPE.get();
        LAST_LOADED_SCOPE.remove();
        return scope;
    }

    public static void beginModuleTrueTracking() {
        MODULE_TRUE_RETURNS.get().push(new boolean[1]);
    }

    public static void markModuleTrueReturn() {
        ArrayDeque<boolean[]> frames = MODULE_TRUE_RETURNS.get();
        if (!frames.isEmpty()) frames.peek()[0] = true;
    }

    private static boolean endModuleTrueTracking() {
        ArrayDeque<boolean[]> frames = MODULE_TRUE_RETURNS.get();
        boolean marked = !frames.isEmpty() && frames.pop()[0];
        if (frames.isEmpty()) MODULE_TRUE_RETURNS.remove();
        return marked;
    }

    /**
     * Public entry point for `do` operator.
     *
     * <p>Always sets %INC and keeps the entry regardless of execution result.
     * This differs from `require` which removes %INC entries on failure.
     *
     * @param runtimeScalar The file, coderef, filehandle, or array reference to execute
     * @param ctx           Execution context (scalar or list)
     * @return Result of execution (undef on error)
     */
    public static RuntimeBase doFile(RuntimeScalar runtimeScalar, int ctx) {
        try (PerlRuntime.Binding ignored = PerlRuntime.current().bind()) {
            return doFile(runtimeScalar, true, false, ctx); // do FILE always sets %INC and keeps it
        }
    }

    /**
     * JVM-backend wrapper for `do FILE` that accepts the compile-time
     * current package as a fallback when the runtime package is not available.
     * An active package established by runtime eval remains authoritative.
     */
    public static RuntimeBase doFileInPackage(RuntimeScalar runtimeScalar, int ctx, String callerPackage) {
        try (PerlRuntime.Binding ignored = PerlRuntime.current().bind()) {
            return doFile(runtimeScalar, true, false, ctx, callerPackage);
        }
    }

    /**
     * JVM-backend wrapper for `require FILE` that accepts the compile-time
     * current package as a fallback (see doFileInPackage above).
     */
    public static RuntimeScalar requireInPackage(RuntimeScalar runtimeScalar, String callerPackage) {
        return requireInPackage(runtimeScalar, callerPackage, RuntimeCode.isCurrentFileScope());
    }

    /** JVM-backend require with file-scope information captured at the call site. */
    public static RuntimeScalar requireInPackage(RuntimeScalar runtimeScalar, String callerPackage,
                                                  boolean fileScopeCallSite) {
        return requireInPackage(runtimeScalar, callerPackage, fileScopeCallSite, 0);
    }

    /** JVM-backend require with the source line mapped from its operator token. */
    public static RuntimeScalar requireInPackage(RuntimeScalar runtimeScalar, String callerPackage,
                                                  boolean fileScopeCallSite, int callSiteLine) {
        try (PerlRuntime.Binding ignored = PerlRuntime.current().bind()) {
            return require(runtimeScalar, callerPackage, true, fileScopeCallSite, callSiteLine);
        }
    }

    /** Interpreter runtime require, distinct from compile-time `use` loads. */
    public static RuntimeScalar requireAtRuntime(RuntimeScalar runtimeScalar) {
        return requireAtRuntime(runtimeScalar, RuntimeCode.isCurrentFileScope());
    }

    /** Interpreter runtime require with file-scope information captured at the call site. */
    public static RuntimeScalar requireAtRuntime(RuntimeScalar runtimeScalar,
                                                  boolean fileScopeCallSite) {
        return requireAtRuntime(runtimeScalar, fileScopeCallSite, 0);
    }

    /** Interpreter require with the source line mapped from its operator token. */
    public static RuntimeScalar requireAtRuntime(RuntimeScalar runtimeScalar,
                                                  boolean fileScopeCallSite, int callSiteLine) {
        try (PerlRuntime.Binding ignored = PerlRuntime.current().bind()) {
            return require(runtimeScalar, null, true, fileScopeCallSite, callSiteLine);
        }
    }

    /**
     * Internal implementation of `do` and `require` operators.
     *
     * <p>This method handles the complex dispatch logic for different argument types:
     *
     * <h3>1. Array Reference: [\&coderef, state...]</h3>
     * <p>When the first element is a code reference:
     * <ul>
     *   <li>Extract the coderef from array[0]</li>
     *   <li>Pass array[1..N] as state parameters to the coderef</li>
     *   <li>Call coderef repeatedly until it returns false</li>
     *   <li>Each call populates $_ with code chunks</li>
     * </ul>
     *
     * <h3>2. Code Reference: \&generator</h3>
     * <p>When a coderef is passed directly:
     * <ul>
     *   <li>Call repeatedly as generator (no state parameters)</li>
     *   <li>Each call should set $_ to next chunk</li>
     *   <li>Return false to signal EOF</li>
     * </ul>
     *
     * <h3>3. Filehandle: $fh</h3>
     * <p>Read entire contents from filehandle and execute.
     *
     * <h3>4. Filename: "Module/Name.pm"</h3>
     * <p>Standard file loading:
     * <ul>
     *   <li>Search @INC directories</li>
     *   <li>Check for .pmc (compiled) version first</li>
     *   <li>Read file and execute</li>
     * </ul>
     *
     * @param runtimeScalar The argument to do/require
     * @param setINC        Whether to set %INC entry for this file
     * @param isRequire     True if called from require (affects %INC cleanup on failure)
     * @param ctx           Execution context (scalar or list)
     * @return Result of execution (undef on error, with $@ or $! set)
     */
    private static RuntimeBase doFile(RuntimeScalar runtimeScalar, boolean setINC, boolean isRequire, int ctx) {
        return doFile(runtimeScalar, setINC, isRequire, ctx, null);
    }

    private static String initialPackageForLoad(String runtimePackage, String explicitPackage,
                                               String callerPackage, boolean inEvalStringBody) {
        if (explicitPackage != null && !explicitPackage.isEmpty()) return explicitPackage;
        if (inEvalStringBody && runtimePackage != null && !runtimePackage.isEmpty()) {
            return runtimePackage;
        }
        if (isNonMainPackage(runtimePackage)) return runtimePackage;
        if (isNonMainPackage(callerPackage)) return callerPackage;
        if (runtimePackage != null && !runtimePackage.isEmpty()) return runtimePackage;
        return callerPackage;
    }

    private static boolean isNonMainPackage(String packageName) {
        return packageName != null && !packageName.isEmpty() && !"main".equals(packageName);
    }

    private static RuntimeBase doFile(RuntimeScalar runtimeScalar, boolean setINC, boolean isRequire, int ctx,
                                      String explicitInitialPackage) {
        return doFile(runtimeScalar, setINC, isRequire, ctx, explicitInitialPackage, false);
    }

    private static RuntimeBase doFile(RuntimeScalar runtimeScalar, boolean setINC, boolean isRequire, int ctx,
                                      String explicitInitialPackage, boolean runtimeRequire) {
        return doFile(runtimeScalar, setINC, isRequire, ctx, explicitInitialPackage, runtimeRequire,
                RuntimeCode.isCurrentFileScope());
    }

    private static RuntimeBase doFile(RuntimeScalar runtimeScalar, boolean setINC, boolean isRequire, int ctx,
                                      String explicitInitialPackage, boolean runtimeRequire,
                                      boolean fileScopeCallSite) {
        return doFile(runtimeScalar, setINC, isRequire, ctx, explicitInitialPackage,
                runtimeRequire, fileScopeCallSite, 0);
    }

    private static RuntimeBase doFile(RuntimeScalar runtimeScalar, boolean setINC, boolean isRequire, int ctx,
                                      String explicitInitialPackage, boolean runtimeRequire,
                                      boolean fileScopeCallSite, int callSiteLine) {
        List<String> incEntriesChecked = INC_ENTRIES_CHECKED.get();
        incEntriesChecked.clear();
        if (runtimeScalar == null || !runtimeScalar.getDefinedBoolean()
                || runtimeScalar.toString().isEmpty()) {
            throw new PerlCompilerException("Missing or undefined argument to "
                    + (isRequire ? "require" : "do"));
        }
        RuntimeScalar.checkTaint(runtimeScalar, isRequire ? "require" : "do");
        // Clear error variables at start
        GlobalVariable.setGlobalVariable("main::@", "");
        GlobalVariable.setGlobalVariable("main::!", "");

        String fileName = runtimeScalar.toString();
        String sanitizedFileName = RuntimeIO.sanitizePathname(
                isRequire ? "require" : "do", fileName);
        if (sanitizedFileName == null) {
            // sanitizePathname has emitted the Perl warning (when enabled) and
            // set $! to ENOENT.  In particular, do FILE returns undef without
            // setting $@, while require formats the corresponding failure.
            return new RuntimeScalar();
        }
        fileName = sanitizedFileName;
        // A require expression may evaluate to a package name such as
        // "Foo::Bar". Keep that spelling for %INC, hooks, and diagnostics,
        // but use Perl's module path when probing the filesystem. In
        // particular, Paths.get("Foo::Bar") throws on Windows because ':'
        // is not a legal filename character there.
        String searchFileName = requireSearchFileName(fileName, isRequire);
        Path fullName = null;
        String code = null;
        String actualFileName = null;

        /** Raw bytes from {@code jar-resource:/PERL5LIB} before decoding — decoded once {@link CompilerOptions} exists. */
        byte[] jarPrefetchedBytes = null;

        // Variables for handling array references with state
        RuntimeCode codeRef = null;
        RuntimeArray stateArgs = null;

        // Variable for storing @INC hook reference
        RuntimeScalar incHookRef = null;

        // ===== STEP 1: Handle ARRAY reference =====
        // Array format: [coderef|filehandle, state...]
        if (runtimeScalar.type == RuntimeScalarType.ARRAYREFERENCE &&
                runtimeScalar.value instanceof RuntimeArray arr) {
            if (arr.size() > 0) {
                RuntimeScalar firstElem = arr.get(0);

                // Case 1a: Array with CODE reference [&coderef, state...]
                // Extract coderef and state parameters for later execution
                if (firstElem.type == RuntimeScalarType.CODE ||
                        (firstElem.type == RuntimeScalarType.REFERENCE &&
                                firstElem.scalarDeref() != null &&
                                firstElem.scalarDeref().type == RuntimeScalarType.CODE)) {
                    // Extract the coderef from first element
                    if (firstElem.type == RuntimeScalarType.CODE) {
                        codeRef = (RuntimeCode) firstElem.value;
                    } else if (firstElem.value instanceof RuntimeCode) {
                        codeRef = (RuntimeCode) firstElem.value;
                    } else {
                        RuntimeScalar deref = firstElem.scalarDeref();
                        if (deref != null && deref.value instanceof RuntimeCode) {
                            codeRef = (RuntimeCode) deref.value;
                        }
                    }

                    // Create arguments array from remaining elements (state parameters)
                    // These will be passed as @_ to the coderef
                    // Note: $_[0] is reserved for filename (undef for generators), state starts at $_[1]
                    stateArgs = new RuntimeArray();
                    stateArgs.push(new RuntimeScalar());  // $_[0] = undef (filename placeholder)
                    for (int i = 1; i < arr.size(); i++) {
                        stateArgs.push(arr.get(i));       // $_[1..N] = state parameters
                    }
                    // Fall through to CODE handling below
                }
                // Case 1b: Array with filehandle [$fh, &filter, state...]
                // Read from filehandle, apply filter if present, then execute
                else if (firstElem.type == RuntimeScalarType.GLOB ||
                        firstElem.type == RuntimeScalarType.GLOBREFERENCE) {
                    // Read content from filehandle
                    code = Readline.readline(firstElem, RuntimeContextType.LIST).toString();

                    // Check if there's a filter (second element)
                    if (arr.size() > 1) {
                        RuntimeScalar secondElem = arr.get(1);
                        if (secondElem.type == RuntimeScalarType.CODE ||
                                (secondElem.type == RuntimeScalarType.REFERENCE &&
                                        secondElem.scalarDeref() != null &&
                                        secondElem.scalarDeref().type == RuntimeScalarType.CODE)) {
                            // Extract filter coderef
                            RuntimeCode filterRef = null;
                            if (secondElem.type == RuntimeScalarType.CODE) {
                                filterRef = (RuntimeCode) secondElem.value;
                            } else if (secondElem.value instanceof RuntimeCode) {
                                filterRef = (RuntimeCode) secondElem.value;
                            } else {
                                RuntimeScalar deref = secondElem.scalarDeref();
                                if (deref != null && deref.value instanceof RuntimeCode) {
                                    filterRef = (RuntimeCode) deref.value;
                                }
                            }

                            if (filterRef != null) {
                                // Apply filter to the content. The filter uses
                                // $_ as scratch space, so swap the slot rather
                                // than mutating the caller's scalar/alias.
                                RuntimeScalar savedDefaultVar = GlobalVariable.getGlobalVariable("main::_");
                                try {
                                    GlobalVariable.aliasGlobalVariable("main::_", new RuntimeScalar(code));

                                    // Build filter args: $_[0] = undef, $_[1..N] = state
                                    RuntimeArray filterArgs = new RuntimeArray();
                                    filterArgs.push(new RuntimeScalar());  // $_[0] = undef
                                    for (int i = 2; i < arr.size(); i++) {
                                        filterArgs.push(arr.get(i));  // $_[1..N] = state
                                    }

                                    // Call the filter
                                    filterRef.apply(filterArgs, RuntimeContextType.SCALAR);

                                    // Get modified content from $_
                                    code = GlobalVariable.getGlobalVariable("main::_").toString();
                                } finally {
                                    GlobalVariable.aliasGlobalVariable("main::_", savedDefaultVar);
                                }
                            }
                        }
                    }
                    // Continue to execution phase with the (possibly filtered) code
                }
                // Case 1c: Array with scalar reference [\'string', $fh, &filter, state...]
                // Concatenate multiple sources (scalar ref + filehandle + optional filter)
                // The filter only applies to filehandle content, not scalar ref "prefix" content
                else if (firstElem.type == RuntimeScalarType.REFERENCE) {
                    StringBuilder unfilteredPrefix = new StringBuilder(); // Scalar refs (unfiltered)
                    StringBuilder filterableContent = new StringBuilder(); // Filehandle content (filterable)
                    RuntimeCode filterRef = null;
                    int filterIndex = -1;

                    // Process array elements
                    for (int i = 0; i < arr.size(); i++) {
                        RuntimeScalar elem = arr.get(i);

                        // Check if this is a filter (CODE ref)
                        boolean isFilter = elem.type == RuntimeScalarType.CODE ||
                                (elem.type == RuntimeScalarType.REFERENCE &&
                                        elem.scalarDeref() != null &&
                                        elem.scalarDeref().type == RuntimeScalarType.CODE);

                        if (isFilter) {
                            // Found the filter - extract it
                            filterIndex = i;
                            if (elem.type == RuntimeScalarType.CODE) {
                                filterRef = (RuntimeCode) elem.value;
                            } else if (elem.value instanceof RuntimeCode) {
                                filterRef = (RuntimeCode) elem.value;
                            } else {
                                RuntimeScalar deref = elem.scalarDeref();
                                if (deref != null && deref.value instanceof RuntimeCode) {
                                    filterRef = (RuntimeCode) deref.value;
                                }
                            }
                            break; // Stop after finding filter
                        }
                        // Scalar reference - goes to unfiltered prefix
                        else if (elem.type == RuntimeScalarType.REFERENCE) {
                            RuntimeScalar deref = elem.scalarDeref();
                            if (deref != null) {
                                unfilteredPrefix.append(deref);
                            }
                        }
                        // Filehandle - goes to filterable content
                        else if (elem.type == RuntimeScalarType.GLOB || elem.type == RuntimeScalarType.GLOBREFERENCE) {
                            filterableContent.append(Readline.readline(elem, RuntimeContextType.LIST).toString());
                        }
                    }

                    // Apply filter to filehandle content only
                    if (filterRef != null) {
                        RuntimeScalar savedDefaultVar = GlobalVariable.getGlobalVariable("main::_");
                        try {
                            GlobalVariable.aliasGlobalVariable("main::_", new RuntimeScalar(filterableContent.toString()));

                            // Build filter args with remaining elements as state
                            RuntimeArray filterArgs = new RuntimeArray();
                            filterArgs.push(new RuntimeScalar());  // $_[0] = undef
                            for (int j = filterIndex + 1; j < arr.size(); j++) {
                                filterArgs.push(arr.get(j));  // $_[1..N] = state
                            }

                            filterRef.apply(filterArgs, RuntimeContextType.SCALAR);
                            filterableContent = new StringBuilder(GlobalVariable.getGlobalVariable("main::_").toString());
                        } finally {
                            GlobalVariable.aliasGlobalVariable("main::_", savedDefaultVar);
                        }
                    }

                    // Concatenate unfiltered prefix + filtered filehandle content
                    code = unfilteredPrefix.toString() + filterableContent;
                }
            }
        }

        // ===== STEP 2: Handle direct CODE reference =====
        // Check if the argument is a CODE reference (not already extracted from array)
        if (codeRef == null && (runtimeScalar.type == RuntimeScalarType.CODE ||
                (runtimeScalar.type == RuntimeScalarType.REFERENCE &&
                        runtimeScalar.scalarDeref() != null &&
                        runtimeScalar.scalarDeref().type == RuntimeScalarType.CODE))) {
            // Extract the coderef
            if (runtimeScalar.type == RuntimeScalarType.CODE) {
                codeRef = (RuntimeCode) runtimeScalar.value;
            } else {
                if (runtimeScalar.value instanceof RuntimeCode) {
                    codeRef = (RuntimeCode) runtimeScalar.value;
                } else {
                    RuntimeScalar deref = runtimeScalar.scalarDeref();
                    if (deref != null && deref.value instanceof RuntimeCode) {
                        codeRef = (RuntimeCode) deref.value;
                    }
                }
            }

            // Create args with filename placeholder if not already set (no state for direct coderef)
            if (stateArgs == null) {
                stateArgs = new RuntimeArray();
                stateArgs.push(new RuntimeScalar());  // $_[0] = undef (filename placeholder)
            }
        }

        // ===== STEP 3: Execute CODE reference as generator =====
        // This handles both array-extracted and direct code references
        if (codeRef != null) {
            // Use the stringified code ref (e.g. "CODE(0x...)") as the
            // filename so __FILE__ inside the do'd source resolves to a
            // sensible non-null value.  Matches real Perl's behaviour;
            // perl5_t/t/op/incfilter.t asserts qr/(?:GLOB|CODE)\(0x[0-9a-f]+\)/.
            actualFileName = fileName;

            // Save the caller's $_ slot (RuntimeScalar reference, not just value)
            // so we can restore it at the end.  Real Perl does this via `local $_`
            // around each generator call; we approximate by swapping the slot.
            RuntimeScalar savedDefaultVar = GlobalVariable.getGlobalVariable("main::_");
            StringBuilder accumulatedCode = new StringBuilder();

            try {
                // Generator pattern: call repeatedly until false is returned.
                // Each call should populate $_ with a chunk of code.
                // State parameters (if any) are passed as @_.
                boolean continueReading = true;

                while (continueReading) {
                    // Install a fresh, untied scalar in the $_ slot for this
                    // iteration.  Using `set("")` on the existing slot would
                    // call STORE on a tied scalar that the generator left
                    // behind in a previous iteration (e.g. the test in
                    // perl5_t/t/op/incfilter.t that ties $_ to a class with
                    // only TIESCALAR/FETCH and no STORE).  Replacing the slot
                    // matches Perl's `local $_` semantics for pp_require.
                    GlobalVariable.aliasGlobalVariable("main::_", new RuntimeScalar(""));

                    // Call the CODE reference with state arguments.
                    // The coderef should populate $_ with content.
                    RuntimeBase result = codeRef.apply(stateArgs, RuntimeContextType.SCALAR);

                    // Get the content from $_ (via FETCH if the generator tied it).
                    RuntimeScalar defaultVar = GlobalVariable.getGlobalVariable("main::_");
                    String chunk = defaultVar.toString();

                    // Accumulate the chunk if not empty
                    if (!chunk.isEmpty()) {
                        accumulatedCode.append(chunk);
                    }

                    // Check if we should continue
                    // Return value of 0/false means EOF
                    continueReading = result.scalar().getBoolean();
                }

                code = accumulatedCode.toString();
                if (code.isEmpty()) {
                    code = null;
                }
            } catch (Exception e) {
                // If there's an error executing the CODE ref, treat as no content
                code = null;
                throw e; // Re-throw to maintain error handling
            } finally {
                // Restore the caller's $_ slot.  Note we restore by re-aliasing
                // the original RuntimeScalar object, not by calling .set(...) —
                // the caller's $_ may itself be tied and we must not invoke STORE.
                GlobalVariable.aliasGlobalVariable("main::_", savedDefaultVar);
            }
        }
        // ===== STEP 4: Handle filehandle =====
        else if (runtimeScalar.type == RuntimeScalarType.GLOB || runtimeScalar.type == RuntimeScalarType.GLOBREFERENCE) {
            // Read entire contents from filehandle
            code = Readline.readline(runtimeScalar, RuntimeContextType.LIST).toString();
            // Use the stringified glob (e.g. "GLOB(0x...)") as the filename so
            // __FILE__ resolves to a sensible non-null value.  Real Perl uses
            // the same scheme — see perl5_t/t/op/incfilter.t which asserts
            // qr/(?:GLOB|CODE)\(0x[0-9a-f]+\)/.
            actualFileName = fileName;
        }
        // ===== STEP 4b: Handle scalar reference (do \$scalar) =====
        else if (runtimeScalar.type == RuntimeScalarType.REFERENCE) {
            // Dereference to get the scalar value
            RuntimeScalar deref = runtimeScalar.scalarDeref();
            if (deref != null) {
                // Treat the dereferenced value as source code
                code = deref.toString();
                // Use a special filename for error reporting
                actualFileName = "(eval)";
            }
        }
        // ===== STEP 5: Handle filename (standard file loading) =====
        // Only process as filename if code hasn't been set yet
        else if (code == null) {

            // AutoLoader derives generated-method paths from %INC.  Bundled
            // modules therefore legitimately require an explicit
            // jar-resource:/PERL5LIB/... path instead of searching that virtual
            // directory through @INC again.
            if (Jar.isJarPath(searchFileName)) {
                URL resource = Jar.getResource(searchFileName);
                if (resource != null && !isDirectoryResource(resource)) {
                    actualFileName = searchFileName;
                    fullName = Paths.get(Jar.toResourcePath(searchFileName));
                    try (InputStream is = resource.openStream()) {
                        jarPrefetchedBytes = is.readAllBytes();
                    } catch (IOException ignored) {
                        fullName = null;
                        jarPrefetchedBytes = null;
                    }
                }
                if (fullName == null) {
                    // An explicit JAR label names one resource. If it is
                    // absent, do not reinterpret it as a relative filesystem
                    // name or probe an adjacent .pmc path through @INC.
                    GlobalVariable.setGlobalVariable("main::!", "No such file or directory");
                    return new RuntimeScalar(); // return undef
                }
            }

            // Check if the filename is an absolute path or starts with ./ or ../
            // and if it exists on the filesystem
            Path filePath = fullName;
            // A jar: label is a virtual runtime path, even when its resource
            // is missing. Do not pass it to the host filesystem provider.
            if (filePath == null && !Jar.isJarPath(searchFileName)) {
                filePath = Paths.get(searchFileName);
            }
            boolean tryDirectPath = filePath != null && (filePath.isAbsolute()
                    || searchFileName.startsWith("./") || searchFileName.startsWith("../"));

            if (tryDirectPath) {
                // For absolute or explicit relative paths, resolve using RuntimeIO.getPath
                filePath = RuntimeIO.resolvePath(searchFileName);
                if (pathExistsOrIsInaccessible(filePath)) {
                    // Check if it's a directory
                    if (Files.isDirectory(filePath)) {
                        GlobalVariable.setGlobalVariable("main::!", "Is a directory");
                        return new RuntimeScalar(); // return undef
                    }
                    fullName = filePath;
                    actualFileName = fullName.toString();
                }
            }

            // If we haven't found the file yet, search in INC directories
            // This handles:
            // 1. Relative module names (e.g., Foo::Bar)
            // 2. Absolute/relative paths that don't exist on filesystem (try @INC hooks only)
            boolean foundDirectory = false;
            if (fullName == null) {
                // Tooling overlays can be selected by launchers such as jcpan.
                // This is deliberately file-specific: globally moving the bundled
                // library ahead of site modules would hide CPAN upgrades.
                String preferred = System.getenv("PERLONJAVA_PREFER_BUNDLED_MODULES");
                if (preferred != null) {
                    for (String candidate : preferred.split(",")) {
                        if (!searchFileName.equals(candidate.trim())) continue;
                        String resourcePath = "/lib/" + searchFileName;
                        URL resource = RuntimeScalar.class.getResource(resourcePath);
                        if (resource != null && !isDirectoryResource(resource)) {
                            actualFileName = GlobalContext.JAR_PERLLIB + "/" + searchFileName;
                            fullName = Paths.get(resourcePath);
                            try (InputStream is = resource.openStream()) {
                                jarPrefetchedBytes = is.readAllBytes();
                            } catch (IOException ignored) {
                                fullName = null;
                                jarPrefetchedBytes = null;
                            }
                        }
                        break;
                    }
                }

                // Search in INC directories
                RuntimeArray incArray = GlobalVariable.getGlobalArray("main::INC");
                RuntimeArray prefetchedIncArray = incArray;

                // The launcher may supply only project test paths. Keep the
                // bundled library available as an implicit fallback searched
                // after the visible entries. Perl never modifies @INC during
                // require, so the fallback is neither added to @INC nor
                // listed in the "@INC entries checked" diagnostic.
                boolean seenBundledInc = false;
                Map<Integer, CachedTiedIncEntry> prefetchedTiedEntries = new HashMap<>();
                for (int i = 0; i < incArray.size(); i++) {
                    RuntimeScalar rawDir = incArray.get(i);
                    RuntimeScalar dir = rawDir;
                    if (rawDir.type == RuntimeScalarType.TIED_SCALAR) {
                        dir = rawDir.tiedFetch();
                        prefetchedTiedEntries.put(i, new CachedTiedIncEntry(rawDir, dir));
                    }
                    if (GlobalContext.JAR_PERLLIB.equals(dir.toString())) {
                        seenBundledInc = true;
                        break;
                    }
                }
                boolean bundledFallbackPending = !seenBundledInc;

                // Re-fetch the global array on every iteration. An @INC hook
                // may replace @INC entirely; Perl continues with the entry at
                // the current numeric position in that replacement.
                for (int i = 0; fullName == null; i++) {
                    incArray = GlobalVariable.getGlobalArray("main::INC");
                    boolean bundledFallback = false;
                    RuntimeScalar dirScalar;
                    if (i < incArray.size()) {
                        dirScalar = incArray.get(i);
                    } else if (bundledFallbackPending) {
                        bundledFallbackPending = false;
                        bundledFallback = true;
                        dirScalar = new RuntimeScalar(GlobalContext.JAR_PERLLIB);
                    } else {
                        break;
                    }

                    // If this is a tied scalar, fetch the actual value
                    if (dirScalar.type == RuntimeScalarType.TIED_SCALAR) {
                        CachedTiedIncEntry prefetched = incArray == prefetchedIncArray
                                ? prefetchedTiedEntries.remove(i) : null;
                        if (prefetched != null && prefetched.tiedScalar() == dirScalar) {
                            dirScalar = prefetched.value();
                        } else {
                            dirScalar = dirScalar.tiedFetch();
                        }
                    }
                    if (!bundledFallback) {
                        incEntriesChecked.add(dirScalar.toString());
                    }

                    // For absolute/relative paths (starting with /, ./, ../), only try hooks
                    // Regular directory entries should be skipped for such paths
                    boolean isHook = dirScalar.type == RuntimeScalarType.CODE ||
                            dirScalar.type == RuntimeScalarType.REFERENCE ||
                            dirScalar.type == RuntimeScalarType.ARRAYREFERENCE ||
                            dirScalar.type == RuntimeScalarType.HASHREFERENCE;

                    if (tryDirectPath && !isHook) {
                        // Skip regular directory entries for absolute/relative paths
                        continue;
                    }

                    // Check if this @INC entry is a CODE reference, ARRAY reference, or blessed object
                    if (isHook) {
                        if (LayeredIOHandle.isLoadingEncodingModule()
                                && ACTIVE_INC_HOOKS.get().contains(incHookIdentity(dirScalar))) {
                            throw new PerlCompilerException(
                                    "Recursive call to Perl_load_module in PerlIO_find_layer at :encoding layer");
                        }
                        // Perl exposes the current @INC slot through $INC
                        // while a hook runs. Clearing it asks require to
                        // restart from slot zero after replacing @INC.
                        RuntimeScalar incCursor = getGlobalVariable("main::INC");
                        incCursor.set(i);
                        RuntimeList hookResult = invokeIncHook(dirScalar, fileName);
                        if (!incCursor.getDefinedBoolean()) {
                            i = -1;
                            continue;
                        }
                        if (hookResult != null) {
                            IncHookSource hookSource;
                            try {
                                hookSource = readIncHookSource(hookResult);
                            } catch (PerlExitException e) {
                                throw e;
                            } catch (Throwable t) {
                                if (isRequire && setINC) {
                                    getGlobalHash("main::INC").elements.put(fileName, new RuntimeScalar());
                                }
                                GlobalVariable.setGlobalVariable("main::@", findInnermostCause(t).getMessage());
                                return new RuntimeScalar();
                            }
                            if (hookSource != null) {
                                code = hookSource.code;
                                actualFileName = incHookFileName(dirScalar, fileName);
                                incHookRef = dirScalar;
                                break;
                            }
                        }
                        // If hook returned undef or we couldn't use the result, continue to next @INC entry
                        continue;
                    }

                    // Original string handling for directory paths
                    String dirName = dirScalar.toString();
                    if (dirName.indexOf('\0') >= 0) {
                        RuntimeIO.sanitizePathname("@INC entry for require", dirName);
                        continue;
                    }
                    String jarDirectory = jarPerlLibPath(dirName);
                    if (jarDirectory != null) {
                        // JAR-backed @INC entries may name a nested directory,
                        // such as jar-resource:/PERL5LIB/Pod, optionally prefixed by a
                        // temporary host path. Resolve them as resources instead
                        // of passing the virtual path to the host filesystem.
                        String resourceDirectory = jarDirectory.equals(GlobalContext.JAR_PERLLIB)
                                ? "/lib" : Jar.toResourcePath(jarDirectory);
                        String resourcePath = resourceDirectory + "/" + searchFileName;
                        URL resource = RuntimeScalar.class.getResource(resourcePath);
                        // Case-variant fallback: macOS builds store Sys/ioctl.ph but
                        // Perl code expects sys/ioctl.ph (lowercase). Try swapping
                        // the case of the first letter of the first path component.
                        if (resource == null && searchFileName.contains("/")) {
                            String first = searchFileName.substring(0, 1);
                            String alt = first.equals(first.toLowerCase())
                                    ? first.toUpperCase() + searchFileName.substring(1)
                                    : first.toLowerCase() + searchFileName.substring(1);
                            resource = RuntimeScalar.class.getResource(resourceDirectory + "/" + alt);
                        }
                        if (resource != null && !isDirectoryResource(resource)) {
                            // Use the canonical bundled-resource format for %INC.
                            actualFileName = GlobalContext.JAR_PERLLIB + "/" + searchFileName;
                            fullName = Paths.get(resourcePath);  // Just for compatibility

                            try (InputStream is = resource.openStream()) {
                                jarPrefetchedBytes = is.readAllBytes();
                                break;
                            } catch (IOException e1) {
                                jarPrefetchedBytes = null;
                                // Continue to next directory
                            }
                        }
                    } else {
                        // Use RuntimeIO.getPath to properly resolve the directory path first
                        Path dirPath = RuntimeIO.resolvePath(dirName);
                        if (searchFileName.endsWith(".pm")) {
                            // Try to find a .pmc file
                            Path fullPath = dirPath.resolve(searchFileName + "c");
                            if (Files.exists(fullPath) && !Files.isDirectory(fullPath)) {
                                fullName = fullPath;
                                // Preserve the @INC entry's relativity for display/error messages
                                // (Perl 5 uses "lib/Foo.pm" not "/abs/path/lib/Foo.pm")
                                // Strip trailing slash from dirName to avoid double slashes
                                String cleanDir = displayIncDirectory(dirName);
                                actualFileName = cleanDir.equals(".")
                                        ? searchFileName + "c"
                                        : cleanDir + "/" + searchFileName + "c";
                                break;
                            }
                        }
                        Path fullPath = dirPath.resolve(searchFileName);
                        if (pathExistsOrIsInaccessible(fullPath)) {
                            // Check if it's a directory
                            if (Files.isDirectory(fullPath)) {
                                // Track that we found a directory (for EISDIR error)
                                foundDirectory = true;
                                // Continue searching in other @INC directories
                                continue;
                            }
                            fullName = fullPath;
                            // Preserve the @INC entry's relativity for display/error messages
                            // Strip trailing slash from dirName to avoid double slashes
                            String cleanDir = displayIncDirectory(dirName);
                            actualFileName = cleanDir.equals(".")
                                    ? searchFileName
                                    : cleanDir + "/" + searchFileName;
                            break;
                        }
                    }
                }
            }

            if (fullName == null && code == null) {
                if (foundDirectory) {
                    GlobalVariable.setGlobalVariable("main::!", "Is a directory");
                } else {
                    GlobalVariable.setGlobalVariable("main::!", "No such file or directory");
                }
                return new RuntimeScalar(); // return undef
            }
        }

        CompilerOptions parsedArgs = new CompilerOptions();
        parsedArgs.fileName = actualFileName;
        parsedArgs.incHook = incHookRef;
        parsedArgs.disassembleEnabled = RuntimeCode.isDisassemble();
        parsedArgs.useInterpreter = RuntimeCode.isUseInterpreter();
        if (jarPrefetchedBytes != null) {
            code = FileUtils.decodePerlSourceBytes(jarPrefetchedBytes, parsedArgs);
        }
        if (code == null) {
            try {
                // Bundled and @INC-hook sources can already have their bytes
                // while carrying a virtual source label such as
                // jar-resource:/PERL5LIB/strict.pm. Resolve a filesystem path only when
                // source bytes still need to be read; Windows rejects the
                // colon in that virtual label as a path character.
                if (Jar.isJarPath(parsedArgs.fileName)) {
                    URL resource = Jar.getResource(parsedArgs.fileName);
                    if (resource == null) {
                        throw new IOException("No bundled resource for " + parsedArgs.fileName);
                    }
                    try (InputStream is = resource.openStream()) {
                        code = FileUtils.decodePerlSourceBytes(is.readAllBytes(), parsedArgs);
                    }
                } else {
                    // Use the absolute fullName for file I/O (parsedArgs.fileName may be relative).
                    Path readPath = (fullName != null) ? fullName : Paths.get(parsedArgs.fileName);
                    code = FileUtils.readFileWithEncodingDetection(readPath, parsedArgs);
                }
            } catch (IOException e) {
                GlobalVariable.setGlobalVariable("main::!", "Unable to read file " + parsedArgs.fileName);
                return new RuntimeScalar(); // return undef
            }
        }
        parsedArgs.code = code;

        // A runtime assignment to $^P takes effect before a later do FILE.
        // Retain the file under the spelling supplied to do, which is also
        // the key Perl exposes through @{"_<filename"}.  Waiting until the
        // nested compilation has normalized its resolved path (for example
        // "./comp/file" for a lookup through ".") loses that observable name.
        int debugFlags = GlobalVariable.getGlobalVariable(
                GlobalContext.encodeSpecialVar("P")).getInt();
        if ((debugFlags & 0x02) != 0) {
            RuntimeCode.storeProgramSourceLines(code, fileName, null);
        }

        String requireDebugPre = System.getenv("JPERL_REQUIRE_DEBUG");
        if (requireDebugPre != null && !requireDebugPre.isEmpty()) {
            System.err.println((isRequire ? "require" : "do") + " loading " + fileName + " => " + parsedArgs.fileName);
        }

        // Set %INC if requested (before execution)
        if (setINC) {
            // Check if the hook already set %INC to a custom value
            RuntimeHash incHash = getGlobalHash("main::INC");
            RuntimeScalar existingIncValue = incHash.elements.get(fileName);

            // Only set %INC if the hook didn't already set it
            if (existingIncValue == null || !existingIncValue.defined().getBoolean()) {
                // If we used an @INC hook, store the hook reference; otherwise store the filename
                RuntimeScalar incValue = (parsedArgs.incHook != null)
                        ? parsedArgs.incHook
                        : new RuntimeScalar(parsedArgs.fileName);
                incHash.put(fileName, incValue);
            } else if (parsedArgs.incHook != null) {
                // Hook set %INC to a custom value - use that for actualFileName if it's a string
                if (existingIncValue.type == RuntimeScalarType.STRING) {
                    parsedArgs.fileName = existingIncValue.toString();
                }
            }
        }

        RuntimeList result;
        PerlLanguageProvider.clearLastNestedCompilationScope();
        FeatureFlags outerFeature = Feature.getFeatureManager();
        String savedPackage = InterpreterState.currentPackage.get().toString();

        // Tell the inner compilation to start in the caller's package, rather
        // than defaulting to `main`. This matches Perl 5's behavior for
        // `require FILE` / `do FILE`: code in the required file without an
        // explicit `package` statement runs in the caller's package.
        // InterpreterState.currentPackage is now updated by `package Foo;`
        // declarations in the JVM backend (see EmitOperator.handlePackageOperator).
        CallerStack.CallerInfo loadCaller = CallerStack.peek(0);
        RuntimeCode activeCaller = RuntimeCode.getActiveCodeAt(0);
        boolean loadCallerLineIsFileScopeStart = loadCaller != null
                && activeCaller != null
                && loadCaller.line() == activeCaller.cvStartLine;
        if (fileScopeCallSite && callSiteLine > 0
                && (loadCaller == null || loadCaller.line() <= 0
                        || loadCallerLineIsFileScopeStart)) {
            // File-scope frames can expose the enclosing CV's start line as a
            // placeholder. Use the require token's mapped line only for that
            // placeholder or missing location; other positive caller sites are
            // already authoritative and must remain unchanged.
            String sourceFile = loadCaller == null ? null : loadCaller.filename();
            if (sourceFile == null || sourceFile.isEmpty()
                    || isGenericEvalFilename(sourceFile)) {
                sourceFile = RuntimeCode.getActiveEvalFilename();
                if (sourceFile == null || sourceFile.isEmpty()) {
                    sourceFile = activeCaller == null ? null : activeCaller.cvStartFile;
                }
                if (sourceFile == null || sourceFile.isEmpty()
                        || isGenericEvalFilename(sourceFile)) {
                    sourceFile = RuntimeCode.getActiveSourceFile();
                }
            }
            if (sourceFile != null && !sourceFile.isEmpty()) {
                loadCaller = new CallerStack.CallerInfo(
                        loadCaller == null ? activeCaller == null
                                ? null : activeCaller.packageName : loadCaller.packageName(),
                        sourceFile,
                        callSiteLine);
            }
        }
        if (fileScopeCallSite
                && (loadCaller == null || isGenericEvalFilename(loadCaller.filename()))) {
            String activeSourceFile = RuntimeCode.getActiveEvalFilename();
            if (activeSourceFile == null || activeSourceFile.isEmpty()) {
                activeSourceFile = activeCaller == null ? null : activeCaller.cvStartFile;
            }
            if (activeSourceFile == null || activeSourceFile.isEmpty()
                    || isGenericEvalFilename(activeSourceFile)) {
                activeSourceFile = RuntimeCode.getActiveSourceFile();
            }
            if (activeSourceFile != null && !activeSourceFile.isEmpty()) {
                int loadCallerLine = loadCaller != null
                        ? loadCaller.line()
                        : activeCaller == null ? 0 : activeCaller.cvStartLine;
                loadCaller = new CallerStack.CallerInfo(
                        loadCaller == null ? null : loadCaller.packageName(),
                        activeSourceFile,
                        loadCallerLine);
            }
        }
        String callerPackage = loadCaller == null ? null : loadCaller.packageName();
        String activeEvalFile = RuntimeCode.getActiveEvalFilename();
        boolean inEvalStringBody = activeEvalFile != null
                && activeCaller != null
                && activeEvalFile.equals(activeCaller.cvStartFile)
                && (activeCaller.subName == null || "(eval)".equals(activeCaller.subName));
        // The runtime package is scoped by `package` statements, including
        // package declarations inside eval STRING. An explicit package supplied
        // by the compiler or an active eval STRING body is authoritative even
        // when it is `main`. Use the caller frame only as a fallback when no
        // explicit package or non-main runtime package is active.
        parsedArgs.initialPackage = initialPackageForLoad(
                savedPackage, explicitInitialPackage, callerPackage, inEvalStringBody);
        if (isRequire && explicitInitialPackage != null) {
            // Compile-time `use` and nested requires can change the active
            // package before runtime package state is updated. Keep the
            // required-file caller frame aligned with that source context.
            RuntimeCode.updateRequiredFileCallerPackage(explicitInitialPackage);
        }
        
        // Save and clear %^H (hints hash) to prevent hint leakage into required modules.
        // In Perl >= 5.11 (which we emulate), hints don't leak into require'd files.
        // The hints hash affects compile-time behavior (strict, warnings, features),
        // and a required module should start with clean compile-time state.
        RuntimeHash hintHash = GlobalVariable.getGlobalHash(GlobalContext.encodeSpecialVar("H"));
        java.util.Map<String, RuntimeScalar> savedHintHash = new java.util.HashMap<>(hintHash.elements);
        
        // Notify B::Hooks::EndOfScope that we're starting to load a file
        // This enables on_scope_end callbacks to know which file they belong to
        BHooksEndOfScope.beginFileLoad(parsedArgs.fileName);

        // Source filters installed in the caller's file must not leak into
        // the file being required/do'd, and filters installed inside the
        // required file must not leak back to the caller.  Real Perl scopes
        // filters per compilation unit (PL_compiling / PL_rsfp_filters);
        // we mirror that by snapshotting the outer state and starting with
        // a clean slate, restored unconditionally in the finally below.
        org.perlonjava.runtime.perlmodule.FilterUtilCall.FilterStateSnapshot
                filterSnapshot = org.perlonjava.runtime.perlmodule.FilterUtilCall
                        .saveAndResetFilterState();

        boolean moduleTrueReturn = false;
        beginModuleTrueTracking();
        try {
            Feature.setFeatureManager(new FeatureFlags());
            
            // Clear the hints hash for a fresh compilation context
            hintHash.clearForHintHashContextTransfer();

            // File-scope code in a required file is exposed as an `(eval)`
            // caller frame by Perl. The host executes the compiled unit
            // through an anonymous wrapper, so provide that boundary explicitly.
            // Compile-time use statements invoke require through their parser
            // path without an explicit initial package. Direct require calls
            // carry it from the call site and need the Perl-visible eval frame.
            boolean requiredFileCallerFrame = isRequire
                    && (runtimeRequire || explicitInitialPackage != null)
                    && fileScopeCallSite;
            if (requiredFileCallerFrame) {
                RuntimeCode.pushRequiredFileCallerFrame(
                        parsedArgs.initialPackage,
                        loadCaller == null ? null : loadCaller.filename(),
                        loadCaller == null ? 0 : loadCaller.line());
            }
            try {
                result = PerlLanguageProvider.executePerlCode(parsedArgs, false, ctx);
            } finally {
                if (requiredFileCallerFrame) {
                    RuntimeCode.popRequiredFileCallerFrame();
                }
            }
            ScopedSymbolTable loadedScope = PerlLanguageProvider.takeLastNestedCompilationScope();
            if (loadedScope != null) {
                LAST_LOADED_SCOPE.set(loadedScope);
            }

            // feature 'module_true' relaxes require's true-value contract; it
            // does not alter the value returned by do FILE. In particular,
            // application loaders rely on do preserving a blessed object.
            boolean moduleTrue = Feature.getFeatureManager().isFeatureEnabled("module_true");
            moduleTrueReturn = endModuleTrueTracking();
            if (isRequire && (moduleTrue || moduleTrueReturn)) {
                result = scalarTrue.getList();
            }

            // Clear $@ on success. do FILE is like eval STRING, which clears $@
            // when execution completes normally. Without this, $@ from inner
            // eval { die ... } blocks would leak through to the caller.
            GlobalVariable.setGlobalVariable("main::@", "");
        } catch (PerlExitException e) {
            endModuleTrueTracking();
            // Let exit() propagate through do/require - it should terminate the process,
            // not be caught as a file-loading error
            throw e;
        } catch (Throwable t) {
            endModuleTrueTracking();
            // For require, on compilation failure leave the %INC entry as
            // undef (a marker that this file was tried and failed). Subsequent
            // `require <same-file>` should fail with the cached error rather
            // than re-attempting compilation. Matches Perl 5's behaviour
            // (see comp/require.t tests 24, 27-33).
            if (isRequire && setINC) {
                getGlobalHash("main::INC").elements.put(fileName, new RuntimeScalar());
            }
            GlobalVariable.setGlobalVariable("main::@", ErrorMessageUtil.stringifyException(t));
            return new RuntimeScalar(); // return undef
        } finally {
            // Fire any on_scope_end callbacks registered during this file's loading
            // This must happen BEFORE restoring outer context
            BHooksEndOfScope.endFileLoad(parsedArgs.fileName);
            
            Feature.setFeatureManager(outerFeature);
            InterpreterState.currentPackage.get().set(savedPackage);
            
            // Restore the caller's hints hash
            HintHashRegistry.restoreHintHash(hintHash, savedHintHash);

            // Restore the caller's source-filter state (filters installed
            // inside the required file must not leak back to the caller).
            org.perlonjava.runtime.perlmodule.FilterUtilCall
                    .restoreFilterState(filterSnapshot);
        }

        // Return result based on context
        if (result == null) {
            if (ctx == RuntimeContextType.LIST) {
                return new RuntimeList();
            } else {
                return scalarUndef;
            }
        }

        RuntimeScalar scalarResult = result.scalar();
        if (isRequire && setINC && scalarResult.defined().getBoolean()) {
            if (scalarResult.getBoolean()) {
                applyRuntimeOverride(fileName);
            } else {
                // A false module result permits require to try again.
                getGlobalHash("main::INC").elements.remove(fileName);
            }
        }

        // Return appropriate result based on context
        if (ctx == RuntimeContextType.LIST) {
            return result;
        } else {
            return scalarResult;
        }
    }

    private static boolean isGenericEvalFilename(String filename) {
        if (filename == null) return false;
        String normalized = filename.replace('\\', '/');
        return normalized.equals("(eval)") || normalized.endsWith("/(eval)");
    }

    /** ClassLoader resources can represent directories; Perl require must skip them. */
    /**
     * Distinguish an absent pathname from one that the current effective UID
     * cannot inspect.  {@link Files#exists(Path, java.nio.file.LinkOption...)}
     * returns false for both, but Perl reports the latter as a failed open
     * (with a colon-form diagnostic), not an @INC search miss.
     */
    private static boolean pathExistsOrIsInaccessible(Path path) {
        try {
            Files.readAttributes(path, BasicFileAttributes.class);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException | SecurityException e) {
            return true;
        }
    }

    private static boolean isDirectoryResource(URL resource) {
        try {
            if (resource.openConnection() instanceof JarURLConnection jarConnection) {
                return jarConnection.getJarEntry() != null && jarConnection.getJarEntry().isDirectory();
            }
            if ("file".equals(resource.getProtocol())) {
                return Files.isDirectory(Paths.get(resource.toURI()));
            }
        } catch (Exception ignored) {
            // A resource that cannot be classified will be handled by the normal read path.
        }
        return false;
    }

    /** Return the bundled-library JAR entry embedded in a host @INC path, if present. */
    private static String jarPerlLibPath(String directory) {
        String normalized = directory.replace('\\', '/');
        String marker = GlobalContext.JAR_PERLLIB;
        int markerIndex = normalized.indexOf(marker);
        if (markerIndex < 0) {
            marker = "jar:PERL5LIB";
            markerIndex = normalized.indexOf(marker);
        }
        if (markerIndex < 0) return null;
        if (markerIndex > 0) {
            if (normalized.charAt(markerIndex - 1) != '/') return null;
        }
        int afterMarker = markerIndex + marker.length();
        if (afterMarker < normalized.length() && normalized.charAt(afterMarker) != '/') return null;
        return GlobalContext.JAR_PERLLIB
                + normalized.substring(afterMarker);
    }

    /**
     * Implements Perl's `require` operator.
     *
     * <p>The `require` operator has two distinct behaviors:
     *
     * <h3>1. Version Checking: require VERSION</h3>
     * <p>When given a numeric or vstring value:
     * <ul>
     *   <li>Compare against current Perl version</li>
     *   <li>Throw exception if version requirement not met</li>
     *   <li>Return 1 if version is sufficient</li>
     * </ul>
     *
     * <h3>2. Module Loading: require MODULE</h3>
     * <p>When given a string (module name or filename):
     * <ul>
     *   <li>Check if already loaded in %INC (return 1 if so)</li>
     *   <li>Search @INC directories for the file</li>
     *   <li>Compile and execute the file</li>
     *   <li>Require that execution returns a true value</li>
     *   <li>Add entry to %INC on success</li>
     *   <li>Remove from %INC or mark as undef on failure</li>
     * </ul>
     *
     * <h3>Error Handling</h3>
     * <p>`require` is stricter than `do`:
     * <ul>
     *   <li>Throws exception if file not found</li>
     *   <li>Throws exception if compilation fails</li>
     *   <li>Throws exception if module returns false value</li>
     *   <li>Marks compilation failures as undef in %INC (cached failure)</li>
     * </ul>
     *
     * @param runtimeScalar Module name, filename, or version to require
     * @return Always returns 1 on success (or throws exception)
     * @throws PerlCompilerException if version insufficient, file not found,
     *                               compilation fails, or module returns false
     * @see <a href="https://perldoc.perl.org/functions/require">perldoc require</a>
     */
    public static RuntimeScalar require(RuntimeScalar runtimeScalar) {
        try (PerlRuntime.Binding ignored = PerlRuntime.current().bind()) {
            return require(runtimeScalar, null, false);
        }
    }

    private static RuntimeScalar require(RuntimeScalar runtimeScalar, String explicitInitialPackage,
                                         boolean runtimeRequire) {
        return require(runtimeScalar, explicitInitialPackage, runtimeRequire,
                RuntimeCode.isCurrentFileScope());
    }

    private static RuntimeScalar require(RuntimeScalar runtimeScalar, String explicitInitialPackage,
                                         boolean runtimeRequire, boolean fileScopeCallSite) {
        return require(runtimeScalar, explicitInitialPackage, runtimeRequire,
                fileScopeCallSite, 0);
    }

    private static RuntimeScalar require(RuntimeScalar runtimeScalar, String explicitInitialPackage,
                                         boolean runtimeRequire, boolean fileScopeCallSite,
                                         int callSiteLine) {
        LAST_LOADED_SCOPE.remove();
        // https://perldoc.perl.org/functions/require

        // ===== CASE 1: Version checking =====
        if (runtimeScalar.type == RuntimeScalarType.INTEGER || runtimeScalar.type == RuntimeScalarType.DOUBLE || runtimeScalar.type == RuntimeScalarType.VSTRING || runtimeScalar.type == RuntimeScalarType.BOOLEAN) {
            // `require VERSION` - use version comparison
            String currentVersionStr = Configuration.version;
            String displayVersion = VersionHelper.getDisplayVersionForRequire(runtimeScalar);
            String normalizedRequired = VersionHelper.normalizeVersionForRequireComparison(runtimeScalar);

            if (VersionHelper.isVersionLessForRequire(currentVersionStr, normalizedRequired)) {
                throw new PerlCompilerException("Perl v" + displayVersion + " required");
            }
            return getScalarInt(1);
        }

        // %{^HOOK} is a runtime hook, distinct from the compile-time %^H
        // hints hash.  Its before callback receives an alias to require's
        // filename, and may therefore rewrite the name that gets searched.
        // A CODE value it returns is retained as this invocation's post action.
        // A bareword module name is represented by a read-only literal scalar.
        // The hook contract nevertheless makes $_[0] writable, so use a
        // mutable request-local cell for both the callback and the load.
        RuntimeScalar hookFileName = new RuntimeScalar(runtimeScalar);
        RuntimeScalar postAction = runRequireBeforeHook(hookFileName);
        runtimeScalar = hookFileName;

        // Look up the file name in %INC
        String fileName = runtimeScalar.toString();
        RuntimeHash incHash = getGlobalHash("main::INC");
        if (incHash.elements.containsKey(fileName)) {
            // Check if this was a compilation failure (stored as undef)
            RuntimeScalar incEntry = incHash.elements.get(fileName);
            if (!incEntry.defined().getBoolean()) {
                // Cached compilation failure: report Perl 5's
                // "Attempt to reload <file> aborted." + "Compilation failed in require"
                // (matches comp/require.t test 32 "Compilation failed").
                throw new PerlCompilerException(
                        "Attempt to reload " + fileName + " aborted.\n"
                                + "Compilation failed in require");
            }
            // %! is implemented by ErrnoHash without running Errno.pm, so it
            // records a lightweight "builtin" marker in %INC. A later
            // `use Errno` still needs the Perl bootstrap to install
            // Errno::import and the exported constant subs. Upgrade that
            // marker by loading Errno.pm normally instead of treating it as a
            // completed require.
            if ("Errno.pm".equals(fileName) && "builtin".equals(incEntry.toString())) {
                incHash.elements.remove(fileName);
            } else {
                // module was already loaded successfully - always return exactly 1
                RuntimeScalar loaded = getScalarInt(1);
                runRequireAfterHooks(postAction, fileName);
                return loaded;
            }
        }

        // Call doFile with require-specific behavior - set %INC optimistically
        // require always runs in scalar context
        RuntimeBase baseResult = doFile(runtimeScalar, true, true, RuntimeContextType.SCALAR,
                explicitInitialPackage, runtimeRequire, fileScopeCallSite, callSiteLine);
        RuntimeScalar result = baseResult.scalar();

        String requireDebug = System.getenv("JPERL_REQUIRE_DEBUG");
        if (requireDebug != null && !requireDebug.isEmpty()) {
            // Keep this terse to avoid overwhelming logs.
            boolean defined = result.defined().getBoolean();
            boolean boolValue = defined && result.getBoolean();
            System.err.println("require(" + fileName + ") => defined=" + defined + ", bool=" + boolValue + ", type=" + result.type + ", str=" + result);
        }

        // Check if `do` returned undef (file not found or I/O error)
        if (!result.defined().getBoolean()) {
            String err = getGlobalVariable("main::@").toString();
            String ioErr = getGlobalVariable("main::!").toString();

            String message;
            if (err.isEmpty() && ioErr.isEmpty()) {
                // File executed but returned undef
                message = fileName + " did not return a true value";
                // A module that did not return true was not loaded.  Remove
                // the optimistic entry installed by doFile so a later
                // require retries it instead of treating it as successful.
                incHash.elements.remove(fileName);
                throw new PerlCompilerException(message);
            } else if (err.isEmpty()) {
                message = "No such file or directory".equals(ioErr)
                        ? missingRequireMessage(fileName)
                        : "Can't locate " + fileName + ": " + ioErr;
                // Don't set %INC for file not found errors
                throw new PerlCompilerException(message);
            } else {
                // Build Perl 5-compatible error: original error + "Compilation failed in require"
                String fullErr = err;
                if (!fullErr.endsWith("\n")) {
                    fullErr += "\n";
                }
                message = fullErr + "Compilation failed in require";
                // Mark this file as failed in %INC by setting it to undef
                // (Perl 5's caching mechanism for failed requires). The
                // catch block in doFile already set this entry to undef;
                // we keep it here so subsequent `require <same-file>` short-
                // circuits to "Can't locate ... compilation previously failed"
                // (matching `exists $INC{file}` checks in comp/require.t
                // 24, 28, 30, 33).
                if (!incHash.elements.containsKey(fileName)) {
                    incHash.elements.put(fileName, new RuntimeScalar());
                }
                // Update $@ so eval{} sees the full message (catchEval preserves $@ for PerlCompilerException)
                getGlobalVariable("main::@").set(message);
                throw new PerlCompilerException(message);
            }
        }

        // Check if the result is false (0 or empty string but not undef)
        if (!result.getBoolean()) {
            String message = fileName + " did not return a true value";
            // Remove from %INC since it didn't return true
            incHash.elements.remove(fileName);
            throw new PerlCompilerException(message);
        }

        // Success - %INC was already set by doFile
        // Return the actual result - doFile already applied module_true logic if needed
        // If module_true was enabled, result will be 1
        // If module_true was disabled, result will be the module's actual return value
        runRequireAfterHooks(postAction, fileName);
        return result;
    }

    private static RuntimeScalar runRequireBeforeHook(RuntimeScalar fileName) {
        RuntimeScalar before = getGlobalHash(GlobalContext.encodeSpecialVar("HOOK"))
                .elements.get("require__before");
        if (before == null || before.type != RuntimeScalarType.CODE
                || !(before.value instanceof RuntimeCode callback)) {
            return null;
        }
        RuntimeArray args = new RuntimeArray();
        // @_ aliases arguments.  RuntimeArray.push() intentionally copies a
        // scalar into an independent list slot, which would prevent the hook
        // from rewriting require's filename through $_[0].
        args.elements.add(fileName);
        RuntimeScalar postAction = callback.apply(args, RuntimeContextType.SCALAR).scalar();
        return postAction.type == RuntimeScalarType.CODE ? postAction : null;
    }

    private static void runRequireAfterHooks(RuntimeScalar postAction, String fileName) {
        RuntimeArray args = new RuntimeArray();
        args.push(new RuntimeScalar(fileName));
        if (postAction != null && postAction.value instanceof RuntimeCode callback) {
            callback.apply(args, RuntimeContextType.VOID);
        }
        RuntimeScalar after = getGlobalHash(GlobalContext.encodeSpecialVar("HOOK"))
                .elements.get("require__after");
        if (after != null && after.type == RuntimeScalarType.CODE
                && after.value instanceof RuntimeCode callback) {
            callback.apply(args, RuntimeContextType.VOID);
        }
    }

    /** Perl displays an @INC entry beginning with ./ without that redundant prefix. */
    private static String displayIncDirectory(String directory) {
        String clean = directory.endsWith("/") ? directory.substring(0, directory.length() - 1) : directory;
        return clean.startsWith("./") ? clean.substring(2) : clean;
    }

    /** Convert a dynamic package name to the path Perl searches for require. */
    private static String requireSearchFileName(String fileName, boolean isRequire) {
        if (!isRequire || !fileName.contains("::")) return fileName;
        String path = fileName.replace("::", "/");
        return path.endsWith(".pm") ? path : path + ".pm";
    }

    /** Format Perl's missing-require diagnostic without suggesting invalid module names. */
    private static String missingRequireMessage(String fileName) {
        String displayName = fileName.replace("\0", "\\0");
        if (fileName.indexOf('\0') >= 0) {
            return "Can't locate " + displayName + ": No such file or directory";
        }
        if (fileName.startsWith("/") || fileName.startsWith("./") || fileName.startsWith("../")) {
            return "Can't locate " + displayName;
        }

        List<String> checked = INC_ENTRIES_CHECKED.get();
        StringBuilder incList = new StringBuilder();
        for (int i = 0; i < checked.size(); i++) {
            if (i > 0) incList.append(" ");
            incList.append(checked.get(i));
        }

        String advice = "";
        if (fileName.endsWith(".h")) {
            advice = " (change .h to .ph maybe?) (did you run h2ph?)";
        } else if (fileName.endsWith(".ph")) {
            advice = " (did you run h2ph?)";
        } else if (isModuleFilename(fileName)) {
            String moduleName = fileName.substring(0, fileName.length() - 3).replace("/", "::");
            advice = " (you may need to install the " + moduleName + " module)";
        }
        return "Can't locate " + displayName + " in @INC" + advice
                + " (@INC entries checked: " + incList + ")";
    }

    private static boolean isModuleFilename(String fileName) {
        if (!fileName.endsWith(".pm")) return false;
        String stem = fileName.substring(0, fileName.length() - 3);
        if (stem.isEmpty()) return false;
        String[] parts = stem.split("/", -1);
        for (int partIndex = 0; partIndex < parts.length; partIndex++) {
            String part = parts[partIndex];
            if (part.isEmpty()) return false;
            int offset = 0;
            int first = part.codePointAt(offset);
            // Perl permits numeric package components after the first :: (for
            // example No::1Such), but still rejects a continuation-only
            // Unicode character at a component's first position.
            boolean validStart = first == '_' || Character.isUnicodeIdentifierStart(first)
                    || (partIndex > 0 && first >= '0' && first <= '9');
            if (!validStart) return false;
            offset += Character.charCount(first);
            while (offset < part.length()) {
                int codePoint = part.codePointAt(offset);
                if (!(codePoint == '_' || Character.isUnicodeIdentifierPart(codePoint))) return false;
                offset += Character.charCount(codePoint);
            }
        }
        return true;
    }

    /** Give source returned by an @INC hook the virtual filename Perl exposes. */
    private static String incHookFileName(RuntimeScalar hook, String fileName) {
        String rendered = hook.toStringNoOverload();
        int start = rendered.indexOf("0x");
        int end = rendered.indexOf(')', start);
        if (start >= 0 && end > start) {
            return "/loader/" + rendered.substring(start, end) + "/" + fileName;
        }
        return fileName;
    }

    /** Find an already-defined code slot without creating a placeholder CV. */
    private static RuntimeScalar existingCodeRef(String name) {
        RuntimeScalar code = GlobalVariable.globalCodeRefs.get(name);
        return code == null ? new RuntimeScalar() : code;
    }

    /**
     * Try to call an @INC hook to load a module.
     *
     * <p>@INC can contain:
     * <ul>
     *   <li>CODE reference: call it with ($coderef, $filename)</li>
     *   <li>ARRAY reference: call $array->[0] with ($array, $filename)</li>
     *   <li>Blessed object: call $obj->INC($filename) if the method exists</li>
     * </ul>
     *
     * <p>The hook can return:
     * <ul>
     *   <li>empty list or undef: this hook can't handle it, continue to next @INC entry</li>
     *   <li>a scalar reference containing source to prepend</li>
     *   <li>a filehandle to read</li>
     *   <li>a code reference that generates lines or filters filehandle lines</li>
     *   <li>optional state passed to the code reference as $_[1]</li>
     * </ul>
     *
     * @param hook     The @INC hook (CODE, ARRAY, or blessed reference)
     * @param fileName The file name being required
     * @return The list returned by the hook, or null if hook can't handle this file
     */
    private static RuntimeList tryIncHook(RuntimeScalar hook, String fileName) {
        RuntimeCode codeRef = null;
        RuntimeScalar selfArg = hook;
        RuntimeScalar objectHook = null;
        RuntimeScalar arrayHook = null;
        boolean methodHook = false;

        // First check if it's a blessed object (takes priority over plain refs)
        int blessIdInt = RuntimeScalarType.blessedId(hook);

        // Case 1: Blessed object - try to call INC method
        if (blessIdInt != 0) {
            String blessId = NameNormalizer.getBlessStr(blessIdInt);
            if (blessId != null && !blessId.equals("main")) {
                objectHook = hook;
                // Try to find the INC method or AUTOLOAD
                try {
                    // Try direct INC method first
                    RuntimeScalar method = existingCodeRef(blessId + "::INC");
                    if (method.defined().getBoolean() && method.type == RuntimeScalarType.CODE) {
                        codeRef = (RuntimeCode) method.value;
                        methodHook = true;
                    } else {
                        // Try AUTOLOAD
                        method = existingCodeRef(blessId + "::AUTOLOAD");
                        if (method.defined().getBoolean() && method.type == RuntimeScalarType.CODE) {
                            // Set up $AUTOLOAD variable
                            GlobalVariable.getGlobalVariable(blessId + "::AUTOLOAD").set(blessId + "::INC");
                            codeRef = (RuntimeCode) method.value;
                            methodHook = true;
                        }
                    }
                } catch (Exception e) {
                    // Method not found, return null
                    return null;
                }
            }
        }
        // Case 2: CODE reference
        else if (hook.type == RuntimeScalarType.CODE) {
            codeRef = (RuntimeCode) hook.value;
        }
        // Case 3: REFERENCE to CODE
        else if (hook.type == RuntimeScalarType.REFERENCE && hook.value instanceof RuntimeCode) {
            codeRef = (RuntimeCode) hook.value;
        }
        // Case 4: ARRAY reference (not blessed) - call first element as coderef with array as $self
        else if (hook.type == RuntimeScalarType.ARRAYREFERENCE && hook.value instanceof RuntimeArray arr) {
            if (arr.size() > 0) {
                RuntimeScalar firstElem = arr.get(0);
                int firstBlessId = RuntimeScalarType.blessedId(firstElem);
                if (firstBlessId != 0) {
                    objectHook = firstElem;
                    arrayHook = hook;
                    selfArg = firstElem;
                    String blessId = NameNormalizer.getBlessStr(firstBlessId);
                    RuntimeScalar method = existingCodeRef(blessId + "::INC");
                    if (method.defined().getBoolean() && method.type == RuntimeScalarType.CODE) {
                        codeRef = (RuntimeCode) method.value;
                        methodHook = true;
                    }
                } else if (firstElem.type == RuntimeScalarType.CODE) {
                    codeRef = (RuntimeCode) firstElem.value;
                } else if (firstElem.type == RuntimeScalarType.REFERENCE && firstElem.value instanceof RuntimeCode) {
                    codeRef = (RuntimeCode) firstElem.value;
                }
            }
        }

        if (codeRef == null && objectHook != null) {
            String blessId = NameNormalizer.getBlessStr(RuntimeScalarType.blessedId(objectHook));
            RuntimeScalar incdir = existingCodeRef(blessId + "::INCDIR");
            if (incdir.defined().getBoolean() && incdir.type == RuntimeScalarType.CODE) {
                RuntimeArray args = new RuntimeArray();
                args.push(selfArg);
                args.push(new RuntimeScalar(fileName));
                if (arrayHook != null) args.push(arrayHook);
                RuntimeList directories;
                try {
                    directories = ((RuntimeCode) incdir.value).apply(args, RuntimeContextType.LIST);
                } catch (Throwable t) {
                    throw new PerlCompilerException(findInnermostCause(t).getMessage()
                            + "\nINCDIR method hook died--halting @INC search");
                }
                RuntimeArray incArray = GlobalVariable.getGlobalArray("main::INC");
                int hookIndex = incArray.elements.indexOf(hook);
                if (hookIndex >= 0 && directories != null) {
                    int insertAt = hookIndex + 1;
                    for (Iterator<RuntimeScalar> iterator = directories.iterator(); iterator.hasNext(); ) {
                        RuntimeScalar directory = iterator.next();
                        incArray.elements.add(insertAt++, new RuntimeScalar(directory.toString()));
                    }
                }
                return null;
            }

            if (objectHook.type == RuntimeScalarType.CODE) {
                codeRef = (RuntimeCode) objectHook.value;
            } else {
                String rendered = objectHook.toString();
                if (!rendered.equals(objectHook.toStringNoOverload())) {
                    List<String> checked = INC_ENTRIES_CHECKED.get();
                    if (!checked.isEmpty()) checked.set(checked.size() - 1, rendered);
                    return null;
                }
                String position = arrayHook == null ? "object hook" : "object in ARRAY hook";
                throw new PerlCompilerException("Can't locate object method \"INC\", nor \"INCDIR\" nor string overload via package \""
                        + blessId + "\" in " + position + " in @INC");
            }
        }

        if (codeRef == null) {
            return null;
        }

        // Call the hook with ($self, $filename)
        RuntimeArray args = new RuntimeArray();
        args.push(selfArg);
        args.push(new RuntimeScalar(fileName));

        // Call the hook - if it throws an exception, propagate it
        // This matches Perl's behavior where die() in an @INC hook stops require
        RuntimeList result;
        try {
            result = codeRef.apply(args, RuntimeContextType.LIST);
        } catch (Throwable t) {
            String hookKind = methodHook ? "INC method hook" : "INC sub hook";
            throw new PerlCompilerException(findInnermostCause(t).getMessage()
                    + "\n" + hookKind + " died--halting @INC search");
        }

        // If result is empty or undef, return null to continue to next @INC entry
        if (result == null || result.isEmpty()
                || (result.size() == 1 && !result.scalar().defined().getBoolean())) {
            return null;
        }

        return result;
    }

    private static RuntimeList invokeIncHook(RuntimeScalar hook, String fileName) {
        Set<Object> activeHooks = ACTIVE_INC_HOOKS.get();
        Object hookIdentity = incHookIdentity(hook);
        boolean newlyActive = activeHooks.add(hookIdentity);
        try {
            return tryIncHook(hook, fileName);
        } finally {
            if (newlyActive) activeHooks.remove(hookIdentity);
            if (activeHooks.isEmpty()) ACTIVE_INC_HOOKS.remove();
        }
    }

    private static Object incHookIdentity(RuntimeScalar hook) {
        return hook.value != null ? hook.value : hook;
    }

    private static class IncHookSource {
        final String code;

        IncHookSource(String code) {
            this.code = code;
        }
    }

    private static IncHookSource readIncHookSource(RuntimeList hookResult) {
        if (hookResult == null || hookResult.isEmpty()) {
            return null;
        }

        // Keep compatibility with older internal handling that accepted an
        // array ref from hooks, while the documented Perl API returns a list.
        if (hookResult.size() == 1) {
            RuntimeScalar scalar = hookResult.scalar();
            if (scalar.type == RuntimeScalarType.ARRAYREFERENCE
                    && scalar.value instanceof RuntimeArray array) {
                return readIncHookSource(array);
            }
        }

        return readIncHookSource(new IncHookValues(hookResult));
    }

    private static IncHookSource readIncHookSource(RuntimeArray hookResult) {
        if (hookResult == null || hookResult.size() == 0) {
            return null;
        }

        return readIncHookSource(new IncHookValues(hookResult));
    }

    private static IncHookSource readIncHookSource(IncHookValues values) {
        StringBuilder prefix = new StringBuilder();
        RuntimeScalar filehandle = null;
        RuntimeCode sourceSub = null;
        RuntimeScalar state = null;

        RuntimeScalar first = values.get(0);
        if (first == null || !first.defined().getBoolean()) {
            return null;
        }

        if (isFilehandle(first)) {
            filehandle = first;
        } else if (first.type == RuntimeScalarType.REFERENCE) {
            RuntimeScalar deref = first.scalarDeref();
            if (deref != null) {
                prefix.append(deref);
            }
        } else if (first.type == RuntimeScalarType.CODE) {
            sourceSub = (RuntimeCode) first.value;
        } else {
            return null;
        }

        RuntimeScalar second = values.get(1);
        if (second != null && isFilehandle(second)) {
            filehandle = second;
        }

        RuntimeScalar third = values.get(2);
        if (third != null && third.type == RuntimeScalarType.CODE) {
            sourceSub = (RuntimeCode) third.value;
        }

        // A generator is returned as (\&generator, $state), whereas a
        // filehandle filter uses (\$prefix?, $fh, \&filter, $state).  The
        // state slot therefore depends on which source form the hook chose.
        // Reading only slot 3 drops generator state and makes every call see
        // undef for $_[1].
        state = sourceSub != null && filehandle == null ? values.get(1) : values.get(3);

        if (filehandle != null) {
            String body = readIncHookFilehandle(filehandle, sourceSub, state);
            return new IncHookSource(prefix + body);
        }

        if (sourceSub != null) {
            return new IncHookSource(prefix + readIncHookGenerator(sourceSub, state));
        }

        if (!prefix.isEmpty()) {
            return new IncHookSource(prefix.toString());
        }

        return null;
    }

    private static String readIncHookFilehandle(RuntimeScalar filehandle, RuntimeCode filterSub, RuntimeScalar state) {
        if (filterSub == null) {
            return Readline.readline(filehandle, RuntimeContextType.LIST).toString();
        }

        StringBuilder codeBuilder = new StringBuilder();
        RuntimeScalar savedDefaultVar = GlobalVariable.getGlobalVariable("main::_");
        try {
            RuntimeBase lineBase;
            while ((lineBase = Readline.readline(filehandle, RuntimeContextType.SCALAR)) != null) {
                RuntimeScalar line = lineBase.scalar();
                if (line.type == RuntimeScalarType.UNDEF) {
                    break;
                }

                GlobalVariable.aliasGlobalVariable("main::_", new RuntimeScalar(line.toString()));
                RuntimeBase result = filterSub.apply(incHookFilterArgs(state), RuntimeContextType.SCALAR);
                if (result != null && result.scalar().defined().getBoolean()
                        && !result.scalar().getBoolean()) {
                    break;
                }
                codeBuilder.append(GlobalVariable.getGlobalVariable("main::_"));
            }
        } finally {
            GlobalVariable.aliasGlobalVariable("main::_", savedDefaultVar);
        }
        return codeBuilder.toString();
    }

    private static String readIncHookGenerator(RuntimeCode sourceSub, RuntimeScalar state) {
        StringBuilder codeBuilder = new StringBuilder();
        RuntimeScalar savedDefaultVar = GlobalVariable.getGlobalVariable("main::_");
        try {
            while (true) {
                GlobalVariable.aliasGlobalVariable("main::_", new RuntimeScalar(""));
                RuntimeBase result = sourceSub.apply(incHookFilterArgs(state), RuntimeContextType.SCALAR);
                if (result == null || !result.scalar().getBoolean()) {
                    break;
                }
                String line = GlobalVariable.getGlobalVariable("main::_").toString();
                codeBuilder.append(line);
                if (!line.endsWith("\n")) {
                    codeBuilder.append("\n");
                }
            }
        } finally {
            GlobalVariable.aliasGlobalVariable("main::_", savedDefaultVar);
        }
        return codeBuilder.toString();
    }

    private static RuntimeArray incHookFilterArgs(RuntimeScalar state) {
        RuntimeArray args = new RuntimeArray();
        // @_ aliases the hook-returned state; it does not take a new durable
        // container ownership of it.  RuntimeArray.push() retains reference
        // values, which leaked one state reference for every generator call
        // (including calls that die before returning).
        args.elements.add(new RuntimeScalar(0));
        if (state != null) {
            args.elements.add(state);
        }
        args.elementsAliased = true;
        return args;
    }

    private static boolean isFilehandle(RuntimeScalar scalar) {
        return scalar.type == RuntimeScalarType.GLOB
                || scalar.type == RuntimeScalarType.GLOBREFERENCE;
    }

    private static class IncHookValues {
        private final RuntimeList list;
        private final RuntimeArray array;

        IncHookValues(RuntimeList list) {
            this.list = list;
            this.array = null;
        }

        IncHookValues(RuntimeArray array) {
            this.list = null;
            this.array = array;
        }

        RuntimeScalar get(int index) {
            if (list != null) {
                return index < list.size() ? list.elements.get(index).scalar() : null;
            }
            return index < array.size() ? array.get(index) : null;
        }
    }
}
