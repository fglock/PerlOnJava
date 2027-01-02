package org.perlonjava.backend.bytecode;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.backend.jvm.EmitterMethodCreator;
import org.perlonjava.backend.jvm.JavaClassInfo;
import org.perlonjava.frontend.analysis.CvOptree;
import org.perlonjava.frontend.astnode.AbstractNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.parser.Parser;
import org.perlonjava.frontend.parser.ParserKeywordPlugin;
import org.perlonjava.frontend.parser.SpecialBlockParser;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.regex.RegexQuoteMeta;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.debugger.DebugState;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.BHooksEndOfScope;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;


/**
 * Handler for eval STRING operations in the interpreter.
 * <p>
 * Implements dynamic code evaluation with proper variable capture and error handling:
 * - Parses Perl string to AST
 * - Compiles AST to interpreter bytecode
 * - Captures variables from outer scope
 * - Executes with eval block semantics (catch errors, set $@)
 */
public class EvalStringHandler {

    private static final boolean EVAL_TRACE =
            System.getenv("JPERL_EVAL_TRACE") != null;

    private static void evalTrace(String msg) {
        if (EVAL_TRACE) {
            System.err.println("[eval-trace] " + msg);
        }
    }

    private static final class EvalSeedAlias {
        final char sigil;
        final String fullName;
        final RuntimeBase value;
        final RuntimeBase previousValue;
        final boolean previousTemporary;

        EvalSeedAlias(
                char sigil, String fullName, RuntimeBase value,
                RuntimeBase previousValue, boolean previousTemporary) {
            this.sigil = sigil;
            this.fullName = fullName;
            this.value = value;
            this.previousValue = previousValue;
            this.previousTemporary = previousTemporary;
        }
    }

    private static void deactivateEvalSeedAliases(List<EvalSeedAlias> aliases) {
        for (EvalSeedAlias alias : aliases) {
            switch (alias.sigil) {
                case '$' -> {
                    if (GlobalVariable.scalarSlots().get(alias.fullName) == alias.value) {
                        GlobalVariable.restoreTemporaryGlobalVariable(
                                alias.fullName,
                                alias.previousValue instanceof RuntimeScalar previous
                                        ? previous : null,
                                alias.previousTemporary);
                    }
                }
                case '@' -> {
                    if (GlobalVariable.globalArrays.get(alias.fullName) == alias.value) {
                        if (alias.previousValue instanceof RuntimeArray previous) {
                            GlobalVariable.globalArrays.put(alias.fullName, previous);
                        } else {
                            GlobalVariable.globalArrays.remove(alias.fullName);
                        }
                    }
                }
                case '%' -> {
                    if (GlobalVariable.globalHashes.get(alias.fullName) == alias.value) {
                        if (alias.previousValue instanceof RuntimeHash previous) {
                            GlobalVariable.globalHashes.put(alias.fullName, previous);
                        } else {
                            GlobalVariable.globalHashes.remove(alias.fullName);
                        }
                    }
                }
                default -> {
                }
            }
        }
        aliases.clear();
    }

    /**
     * Evaluate a Perl string dynamically.
     * <p>
     * This implements eval STRING semantics:
     * - Parse and compile the string
     * - Execute in the current scope context
     * - Capture variables referenced from outer scope
     * - Return result or undef on error
     * - Set $@ on error
     *
     * @param perlCode    The Perl code string to evaluate
     * @param currentCode The current InterpretedCode (for context)
     * @param registers   Current register array (for variable access)
     * @param sourceName  Source name for error messages
     * @param sourceLine  Source line for error messages
     * @param callContext The calling context (VOID/SCALAR/LIST) for wantarray inside eval
     * @return RuntimeScalar result of evaluation (undef on error)
     */
    public static RuntimeScalar evalString(String perlCode,
                                           InterpretedCode currentCode,
                                           RuntimeBase[] registers,
                                           String sourceName,
                                           int sourceLine,
                                           int callContext) {
        return evalStringList(perlCode, currentCode, registers, sourceName, sourceLine, callContext, null).scalar();
    }

    public static RuntimeScalar evalString(String perlCode,
                                           InterpretedCode currentCode,
                                           RuntimeBase[] registers,
                                           String sourceName,
                                           int sourceLine,
                                           int callContext,
                                           Map<String, Integer> siteRegistry) {
        return evalStringList(perlCode, currentCode, registers, sourceName, sourceLine, callContext, siteRegistry).scalar();
    }

    public static RuntimeList evalStringList(String perlCode,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext) {
        return evalStringList(perlCode, currentCode, registers, sourceName, sourceLine, callContext, null);
    }

    public static RuntimeList evalStringList(String perlCode,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry) {
        return evalStringList(perlCode, currentCode, registers, sourceName, sourceLine,
                callContext, siteRegistry, -1, -1);
    }

    public static RuntimeList evalStringList(String perlCode,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags) {
        return evalStringList(perlCode, currentCode, registers, sourceName, sourceLine,
                callContext, siteRegistry, siteStrictOptions, siteFeatureFlags, false);
    }

    public static RuntimeList evalStringList(String perlCode,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes) {
        return evalStringList(perlCode, RuntimeScalarType.STRING, currentCode, registers,
                sourceName, sourceLine, callContext, siteRegistry, siteStrictOptions,
                siteFeatureFlags, isEvalbytes, null, -1, false, null, null, 0);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags) {
        return evalStringList(codeScalar, currentCode, registers, sourceName, sourceLine,
                callContext, siteRegistry, siteStrictOptions, siteFeatureFlags, false);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes) {
        // The eval whose source is tainted cannot catch its own security error.
        // Let an enclosing eval block handle it, matching the JVM backend and Perl.
        RuntimeCode.rejectTaintedEval(codeScalar);
        return evalStringList(codeScalar.toString(), codeScalar.type, currentCode, registers,
                sourceName, sourceLine, callContext, siteRegistry, siteStrictOptions,
                siteFeatureFlags, isEvalbytes, null, -1, false, null, null, 0);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes,
                                             String siteWarningBits) {
        return evalStringList(codeScalar, currentCode, registers, sourceName,
                sourceLine, callContext, siteRegistry, siteStrictOptions,
                siteFeatureFlags, isEvalbytes, siteWarningBits, -1);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes,
                                             String siteWarningBits,
                                             int siteRegexDebugFlags) {
        return evalStringList(codeScalar, currentCode, registers, sourceName,
                sourceLine, callContext, siteRegistry, siteStrictOptions,
                siteFeatureFlags, isEvalbytes, siteWarningBits,
                siteRegexDebugFlags, false);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes,
                                             String siteWarningBits,
                                             int siteRegexDebugFlags,
                                             boolean siteEnhancedXx) {
        return evalStringList(codeScalar, currentCode, registers, sourceName, sourceLine,
                callContext, siteRegistry, siteStrictOptions, siteFeatureFlags, isEvalbytes,
                siteWarningBits, siteRegexDebugFlags, siteEnhancedXx, null);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes,
                                             String siteWarningBits,
                                             int siteRegexDebugFlags,
                                             boolean siteEnhancedXx,
                                             Map<String, OperatorNode> siteLexicalSubroutineBindings) {
        return evalStringList(codeScalar, currentCode, registers, sourceName, sourceLine,
                callContext, siteRegistry, siteStrictOptions, siteFeatureFlags, isEvalbytes,
                siteWarningBits, siteRegexDebugFlags, siteEnhancedXx,
                siteLexicalSubroutineBindings, null);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes,
                                             String siteWarningBits,
                                             int siteRegexDebugFlags,
                                             boolean siteEnhancedXx,
                                             Map<String, OperatorNode> siteLexicalSubroutineBindings,
                                             Map<String, ParserKeywordPlugin> siteParserKeywordPlugins) {
        return evalStringList(codeScalar, currentCode, registers, sourceName, sourceLine,
                callContext, siteRegistry, siteStrictOptions, siteFeatureFlags, isEvalbytes,
                siteWarningBits, siteRegexDebugFlags, siteEnhancedXx,
                siteLexicalSubroutineBindings, siteParserKeywordPlugins, 0);
    }

    public static RuntimeList evalStringList(RuntimeScalar codeScalar,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes,
                                             String siteWarningBits,
                                             int siteRegexDebugFlags,
                                             boolean siteEnhancedXx,
                                             Map<String, OperatorNode> siteLexicalSubroutineBindings,
                                             Map<String, ParserKeywordPlugin> siteParserKeywordPlugins,
                                             int siteTryOptions) {
        RuntimeCode.rejectTaintedEval(codeScalar);
        return evalStringList(codeScalar.toString(), codeScalar.type, currentCode, registers,
                sourceName, sourceLine, callContext, siteRegistry, siteStrictOptions,
                siteFeatureFlags, isEvalbytes, siteWarningBits, siteRegexDebugFlags,
                siteEnhancedXx, siteLexicalSubroutineBindings, siteParserKeywordPlugins,
                siteTryOptions);
    }

    private static RuntimeList evalStringList(String perlCode,
                                             int sourceType,
                                             InterpretedCode currentCode,
                                             RuntimeBase[] registers,
                                             String sourceName,
                                             int sourceLine,
                                             int callContext,
                                             Map<String, Integer> siteRegistry,
                                             int siteStrictOptions,
                                             int siteFeatureFlags,
                                             boolean isEvalbytes,
                                             String siteWarningBits,
                                             int siteRegexDebugFlags,
                                             boolean siteEnhancedXx,
                                             Map<String, OperatorNode> siteLexicalSubroutineBindings,
                                             Map<String, ParserKeywordPlugin> siteParserKeywordPlugins,
                                             int siteTryOptions) {
        try (PerlRuntime.Binding runtimeBinding = PerlRuntime.current().bind()) {
        PerlLanguageProvider.CompilationLockGuard compilationLock =
                PerlLanguageProvider.acquireCompilationLock();
        List<EvalSeedAlias> seedAliases = new ArrayList<>();
        ScopedSymbolTable savedCurrentScope = SpecialBlockParser.getCurrentScope();
        ScopedSymbolTable compileTimeMutationScope = SpecialBlockParser.getCompileTimeMutationScope();
        boolean savedCurrentScopeUtf8 = savedCurrentScope.isStrictOptionEnabled(Strict.HINT_UTF8);
        boolean savedMutationScopeUtf8 = compileTimeMutationScope.isStrictOptionEnabled(Strict.HINT_UTF8);
        RuntimeHash activeHintHash = GlobalVariable.getGlobalHash(GlobalContext.encodeSpecialVar("H"));
        boolean hintHashEmpty = activeHintHash.elements.isEmpty();
        Map<String, RuntimeScalar> savedHintHash;
        if (hintHashEmpty) {
            savedHintHash = Collections.emptyMap();
        } else {
            savedHintHash = new HashMap<>(activeHintHash.elements.size());
            for (Map.Entry<String, RuntimeScalar> entry : activeHintHash.elements.entrySet()) {
                savedHintHash.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
            }
        }
        int savedCallSiteHintHashId = HintHashRegistry.getCallSiteHintHashId();
        Map<String, RuntimeScalar> lexicalHintHash =
                HintHashRegistry.getCurrentCallSiteScalarHintHash();
        if (lexicalHintHash != null) {
            activeHintHash.clearForHintHashContextTransfer();
            activeHintHash.elements.putAll(lexicalHintHash);
        }
        List<LexerToken> evalTokens = null;
        String evalFileName = null;
        Node evalAst = null;
        boolean compiledSuccessfully = false;
        InterpretedCode evalCode = null;
        try {
            evalTrace("EvalStringHandler enter ctx=" + callContext + " srcName=" + sourceName +
                    " srcLine=" + sourceLine + " codeLen=" + (perlCode != null ? perlCode.length() : -1) +
                    " sourceType=" + sourceType);
            // Step 1: Clear $@ at start of eval
            GlobalVariable.setGlobalVariable("main::@", "");

            int inheritedStrictOptions = siteStrictOptions >= 0
                    ? siteStrictOptions
                    : currentCode != null ? currentCode.strictOptions : 0;
            inheritedStrictOptions = Strict.forStringEval(
                    inheritedStrictOptions, !activeHintHash.elements.isEmpty(), isEvalbytes);
            int inheritedFeatureFlags = siteFeatureFlags >= 0
                    ? siteFeatureFlags
                    : currentCode != null ? currentCode.featureFlags : 0;
            boolean byteStringUtf8Source = !isEvalbytes
                    && sourceType == RuntimeScalarType.BYTE_STRING
                    && ((inheritedStrictOptions & Strict.HINT_UTF8) != 0
                        || RuntimeCode.shouldDecodeEvalbytesUtf8Source(perlCode))
                    && !RuntimeCode.featureFlagsContain(inheritedFeatureFlags, "unicode_eval");
            if ((isEvalbytes && RuntimeCode.shouldDecodeEvalbytesUtf8Source(perlCode))
                    || byteStringUtf8Source) {
                perlCode = RuntimeCode.decodeEvalbytesUtf8Source(perlCode);
            }

            // Step 2: Parse the string to AST
            Lexer lexer = new Lexer(perlCode);
            List<LexerToken> tokens = lexer.tokenize();
            evalTokens = tokens;

            // Create minimal EmitterContext for parsing
            // IMPORTANT: Inherit strict/feature/warning flags from parent scope
            // This matches Perl's eval STRING semantics where eval inherits lexical pragmas
            // Generate a unique eval filename so ByteCodeSourceMapper entries from
            // different evals don't collide (each eval's token indices start from 0,
            // so sharing a single filename would mix package-at-location data).
            evalFileName = RuntimeCode.getNextEvalFilename(sourceName);
            if (DebugState.isDebugMode() && sourceName != null && sourceLine > 0) {
                evalFileName += "[" + sourceName + ":" + sourceLine + "]";
            }

            CompilerOptions opts = new CompilerOptions();
            opts.useInterpreter = RuntimeCode.isUseInterpreter();
            opts.fileName = evalFileName;
            configureEvalSourceOptions(opts, perlCode,
                    byteStringUtf8Source ? RuntimeScalarType.STRING : sourceType,
                    isEvalbytes);
            ScopedSymbolTable symbolTable = new ScopedSymbolTable();
            symbolTable.setSyntaxKeywordTryOptionsMask(siteTryOptions);

            // Add standard variables that are always available in eval context.
            // This matches PerlLanguageProvider and evalStringWithInterpreter which
            // ensure @_ is visible in the symbol table. Without this, named subs
            // parsed inside this eval (e.g., eval q{sub foo { shift }}) would get
            // an empty filteredSnapshot and fail strict vars checks for @_.
            symbolTable.enterScope();
            symbolTable.addVariable("this", "", null);
            symbolTable.addVariable("@_", "our", null);
            symbolTable.addVariable("wantarray", "", null);

            // Seed the symbol table with the caller's visible lexical variables so
            // that parse-time name resolution inside the eval body can find them.
            //
            // Without this, named subs inside the eval that reference outer `my`
            // variables would fail with "Global symbol requires explicit package
            // name" (parse-time strict-vars check in Variable.java:285), and if
            // they got past parse, their JVM-compiled closure would capture the
            // wrong thing because `SubroutineParser.handleNamedSub` relies on
            // `parser.ctx.symbolTable` to decide what to capture.
            //
            // We use the same "BEGIN package alias" trick that the JVM backend
            // uses in `RuntimeCode.evalStringHelper` (search for
            // `PersistentVariable.beginPackage`): each captured `my` variable is
            // aliased into a fresh package global under
            // `PerlOnJava::_BEGIN_<id>::<name>`, and seeded into the parser's
            // symbol table as `our` with that package. When a named sub inside
            // the eval is later compiled by `SubroutineParser.handleNamedSub`,
            // it goes through the `decl == "our"` branch (line 1153), resolves
            // the global by the aliased name, and picks up the real runtime
            // value shared with the outer scope.
            //
            // Parsing flow is unaffected for direct references: the interpreter
            // (BytecodeCompiler) uses its OWN parentRegistry-populated symbol
            // table for variable resolution, so direct `$y` in the eval body
            // still resolves to the captured-register path.
            //
            // We compute the capturedVars/adjustedRegistry up-front so the
            // seeding step sees the final, filtered set of variables.
            //
            // See dev/design/nested-eval-string-lexicals.md for full background.
            RuntimeBase[] capturedVars = new RuntimeBase[0];
            Map<String, Integer> adjustedRegistry = null;
            Map<String, Integer> registry = siteRegistry != null ? siteRegistry
                    : (currentCode != null ? currentCode.variableRegistry : null);
            if (registry != null && currentCode != null
                    && currentCode.closedOverVariables != null
                    && !currentCode.closedOverVariables.isEmpty()) {
                // A closure's lexical pad can contain cells that were not
                // referenced by the enclosing eval call site itself. String
                // eval is compiled in the active lexical scope, so retain
                // those cells for generated named subs as well.
                registry = new HashMap<>(registry);
                int nextIndex = 3;
                for (Integer index : registry.values()) {
                    if (index != null) nextIndex = Math.max(nextIndex, index + 1);
                }
                for (String varName : currentCode.closedOverVariables.keySet()) {
                    registry.putIfAbsent(varName, nextIndex++);
                }
            }
            // Perl gives eval STRING a special pad lookup when the eval site
            // was lexically compiled in package DB: use the active caller's
            // cells, not the DB helper's definition-time closure.  Deliberately
            // use compilePackage here; a sub named DB::foo but declared in
            // package main does not acquire DB's special behavior.
            Map<String, RuntimeBase> dbCallerLexicals = currentCode != null
                    ? RuntimeCode.getDbEvalCallerLexicals(currentCode.compilePackage)
                    : Map.of();
            // A nested callback can carry a lexical in its closure even when
            // the register index in the enclosing eval site's registry no
            // longer addresses that cell. Prefer the active pad by name; the
            // register array remains the fallback for values not materialized
            // in the active lexical frame.
            Map<String, RuntimeBase> activeLexicals = currentCode != null
                    ? RuntimeCode.snapshotActiveLexicals(currentCode)
                    : Map.of();
            if (registry != null) {
                List<Map.Entry<String, Integer>> sortedVars = new ArrayList<>(registry.entrySet());
                sortedVars.sort(Map.Entry.comparingByValue());
                List<RuntimeBase> capturedList = new ArrayList<>();
                adjustedRegistry = new HashMap<>();
                adjustedRegistry.put("this", 0);
                adjustedRegistry.put("@_", 1);
                adjustedRegistry.put("wantarray", 2);
                // Per-eval-invocation unique alias namespace for seeded lexicals.
                int seedBeginId = EmitterMethodCreator.classCounter.getAndIncrement();
                String seedPkg = PersistentVariable.beginPackage(seedBeginId);
                int captureIndex = 0;
                for (Map.Entry<String, Integer> entry : sortedVars) {
                    String varName = entry.getKey();
                    int parentRegIndex = entry.getValue();
                    if (parentRegIndex < 3) continue;
                    if ((registers == null || parentRegIndex >= registers.length)
                            && !activeLexicals.containsKey(varName)
                            && !dbCallerLexicals.containsKey(varName)) continue;
                    RuntimeBase registerValue = registers != null
                            && parentRegIndex < registers.length
                            ? registers[parentRegIndex] : null;
                    RuntimeBase value = dbCallerLexicals.containsKey(varName)
                            ? dbCallerLexicals.get(varName)
                                    : registerValue != null
                                    ? registerValue
                                    : activeLexicals.get(varName);
                    // An `our` scalar resolves by name at use time, as in Perl. A container
                    // captured earlier may have left its stash, so take the current one
                    // instead of re-linking the stale container.
                    String ourPackage = currentCode != null && currentCode.ourVariableRegistry != null
                            && varName.startsWith("$") && varName.length() > 1
                            ? currentCode.ourVariableRegistry.get(varName) : null;
                    // Synthetic _BEGIN_ packages are parse-time aliases for a
                    // lexical cell. Their global alias is removed before the
                    // eval body runs, so nested evals must retain the cell
                    // already present in the caller's register.
                    if (ourPackage != null && !ourPackage.startsWith("PerlOnJava::_BEGIN_")) {
                        value = GlobalVariable.getGlobalVariable(
                                ourPackage + "::" + varName.substring(1));
                    }
                    // Skip non-Perl values (like Iterator objects from for loops).
                    if (value == null) {
                        // Null is fine — capture it.
                    } else if (value instanceof RuntimeScalar scalar) {
                        if (scalar.value instanceof java.util.Iterator) continue;
                    } else if (!(value instanceof RuntimeArray ||
                            value instanceof RuntimeHash ||
                            value instanceof RuntimeCode)) {
                        continue;
                    }
                    capturedList.add(value);
                    int newRegIndex = 3 + captureIndex;
                    adjustedRegistry.put(varName, newRegIndex);
                    captureIndex++;

                    // Alias this variable into the seed package's globals AND
                    // declare it as `our` in the parser's symbol table so named
                    // subs inside the eval body capture it correctly via the
                    // JVM subroutine-compilation path.
                    if (varName.length() < 2) continue;
                    char sigil = varName.charAt(0);
                    if (sigil != '$' && sigil != '@' && sigil != '%') continue;
                    String bareName = varName.substring(1);
                    String fullName = seedPkg + "::" + bareName;
                    if (sigil == '$' && value instanceof RuntimeScalar rs) {
                        RuntimeScalar previous = GlobalVariable.scalarSlots().get(fullName);
                        boolean previousTemporary =
                                GlobalVariable.isTemporaryGlobalAlias(fullName);
                        GlobalVariable.aliasTemporaryGlobalVariable(fullName, rs);
                        seedAliases.add(new EvalSeedAlias(
                                sigil, fullName, rs, previous, previousTemporary));
                    } else if (sigil == '@' && value instanceof RuntimeArray ra) {
                        RuntimeArray previous = GlobalVariable.globalArrays.put(fullName, ra);
                        seedAliases.add(new EvalSeedAlias(sigil, fullName, ra, previous, false));
                    } else if (sigil == '%' && value instanceof RuntimeHash rh) {
                        RuntimeHash previous = GlobalVariable.globalHashes.put(fullName, rh);
                        seedAliases.add(new EvalSeedAlias(sigil, fullName, rh, previous, false));
                    } else {
                        // Sigil / value-type mismatch (e.g. captured as null).
                        // Skip the alias but still proceed to the symbol-table
                        // seeding below — it keeps parse-time checks happy
                        // even when the runtime capture is missing.
                    }
                    if (symbolTable.getSymbolEntry(varName) == null) {
                        symbolTable.addVariable(varName, "our", seedPkg, null);
                    }
                }
                capturedVars = capturedList.toArray(new RuntimeBase[0]);
                if (EVAL_TRACE) {
                    evalTrace("EvalStringHandler varRegistry keys=" + registry.keySet());
                    evalTrace("EvalStringHandler adjustedRegistry=" + adjustedRegistry);
                    evalTrace("EvalStringHandler seedPkg=" + seedPkg);
                    for (int ci = 0; ci < capturedVars.length; ci++) {
                        evalTrace("EvalStringHandler captured[" + ci + "]=" + (capturedVars[ci] != null ? capturedVars[ci].getClass().getSimpleName() + ":" + capturedVars[ci] : "null"));
                    }
                }
            }

            // Inherit the caller's `our` aliases. In Perl 5, `our $foo` creates
            // a lexical alias that survives `package Bar;` inside the same
            // compilation unit, including inside eval STRING bodies compiled
            // within that unit. Seed the eval's symbol table with the same
            // aliases so that inner `package Foo; $bar` still resolves to
            // the originally-declared package.
            if (currentCode != null && currentCode.ourVariableRegistry != null) {
                for (Map.Entry<String, String> ourEntry : currentCode.ourVariableRegistry.entrySet()) {
                    String varName = ourEntry.getKey();
                    String declPkg = ourEntry.getValue();
                    if (varName == null || declPkg == null) continue;
                    if (symbolTable.getSymbolEntry(varName) == null) {
                        symbolTable.addVariable(varName, "our", declPkg, null);
                    }
                }
            }
            if (siteLexicalSubroutineBindings != null) {
                symbolTable.copyLexicalSubroutineBindings(siteLexicalSubroutineBindings);
            }
            if (siteParserKeywordPlugins != null) {
                for (Map.Entry<String, ParserKeywordPlugin> entry : siteParserKeywordPlugins.entrySet()) {
                    symbolTable.registerParserKeywordPlugin(entry.getKey(), entry.getValue());
                }
            }

            // Inherit lexical pragma flags from parent if available
            if (currentCode != null) {
                int strictOpts = inheritedStrictOptions;
                int featFlags = (siteFeatureFlags >= 0) ? siteFeatureFlags : currentCode.featureFlags;
                symbolTable.strictOptionsStack.pop();
                symbolTable.strictOptionsStack.push(strictOpts);
                symbolTable.featureFlagsStack.pop();
                symbolTable.featureFlagsStack.push(featFlags);
                symbolTable.invalidateWarningBitsCache();
                symbolTable.warningFlagsStack.pop();
                symbolTable.warningFlagsStack.push((java.util.BitSet) currentCode.warningFlags.clone());
                WarningFlags.setWarningBitsFromString(symbolTable, siteWarningBits);
                // Eval runs as a separate interpreted-code frame, so its entry
                // clears the dynamic warning-scope local from the caller. Seed
                // parsing from that active scope so inherited `no warnings`
                // categories remain attached to the eval code; pragmas in the
                // eval can still override them as normal.
                int warningScope = GlobalVariable.getGlobalVariable(
                        GlobalContext.WARNING_SCOPE).getInt();
                for (String category : WarningFlags.getDisabledWarningsInScope(warningScope)) {
                    symbolTable.disableWarningCategory(category);
                }
            }
            symbolTable.setEnhancedXxEnabled(siteEnhancedXx);
            int effectiveRegexDebugFlags = siteRegexDebugFlags;
            if (effectiveRegexDebugFlags < 0) {
                effectiveRegexDebugFlags = 0;
                if ((inheritedStrictOptions & Strict.HINT_RE_DEBUG) != 0) {
                    effectiveRegexDebugFlags |= RuntimeRegex.LEXICAL_DEBUG_COMPILE
                            | RuntimeRegex.LEXICAL_DEBUG_EXECUTE;
                }
                if ((inheritedStrictOptions & Strict.HINT_RE_DEBUGCOLOR) != 0) {
                    effectiveRegexDebugFlags |= RuntimeRegex.LEXICAL_DEBUG_COLOR;
                }
            }
            symbolTable.setLexicalRegexDebugFlags(effectiveRegexDebugFlags);

            // Use runtime package (maintained by PUSH_PACKAGE/SET_PACKAGE opcodes).
            // This correctly reflects the current package scope when eval STRING runs
            // inside dynamic package blocks like: package Foo { eval("__PACKAGE__") }
            // For INIT/END blocks, the runtime package is set by the block's own
            // PUSH_PACKAGE opcode before execution begins.
            String compilePackage = InterpreterState.currentPackage.get().toString();
            symbolTable.setCurrentPackage(compilePackage, false);

            evalTrace("EvalStringHandler compilePackage=" + compilePackage + " fileName=" + opts.fileName);

            ErrorMessageUtil errorUtil = new ErrorMessageUtil(evalFileName, tokens, perlCode);
            EmitterContext ctx = new EmitterContext(
                    new JavaClassInfo(),
                    symbolTable,
                    null, // mv
                    null, // cw
                    callContext,
                    false, // isBoxed
                    errorUtil,
                    opts,
                    new RuntimeArray()  // unitcheckBlocks belong to this eval compilation unit
            );

            Parser parser = new Parser(ctx, tokens);
            parser.parsingEvalString = true;
            Node ast;
            BHooksEndOfScope.beginFileLoad(evalFileName);
            String savedRegexWarningBits = RegexQuoteMeta.getParserWarningBits();
            RegexQuoteMeta.setParserWarningBits(siteWarningBits);
            try {
                SpecialBlockParser.setCurrentScope(symbolTable);
                SpecialBlockParser.pushCompileTimeMutationScope(symbolTable);
                try {
                    ast = parser.parse();
                } finally {
                    SpecialBlockParser.popCompileTimeMutationScope();
                    SpecialBlockParser.setCurrentScope(savedCurrentScope);
                }
                evalAst = ast;
            } finally {
                RegexQuoteMeta.setParserWarningBits(savedRegexWarningBits);
                BHooksEndOfScope.endFileLoad(evalFileName);
            }

            // Transfer parse-time flags to the AST root so BytecodeCompiler can
            // skip analysis passes that aren't needed for this eval string.
            if (ast instanceof AbstractNode astNode) {
                if (parser.parsedGoto)        astNode.setAnnotation("hasGoto", true);
                if (parser.parsedLabels)      astNode.setAnnotation("hasLabels", true);
                if (parser.parsedDefer)       astNode.setAnnotation("hasDefer", true);
                if (parser.parsedGiven)       astNode.setAnnotation("hasGiven", true);
                if (parser.parsedEvalOrRegex) astNode.setAnnotation("hasEvalOrRegex", true);
                if (parser.parsedNamedSub)    astNode.setAnnotation("hasNamedSub", true);
            }

            // UNITCHECK blocks registered by an eval STRING run as soon as
            // that compilation unit has finished, before the eval body runs.
            SpecialBlock.runUnitcheckBlocks(ctx.unitcheckBlocks);

            // (Captured variables and adjustedRegistry were computed above,
            //  before parsing, so the parser's symbol table could be seeded
            //  with consistent register indices.)

            // Step 4: Compile AST to interpreter bytecode with adjusted variable registry.
            // The compile-time package is already propagated via ctx.symbolTable.
            // NOTE: We do NOT propagate 'our' decls from the seeded symbol table here,
            // because nested evals (this code path) inject captured outer `my` variables
            // as `our` in a synthetic seed package purely for parser purposes. Those
            // captured-lexical variables must still live in registers at runtime, so
            // we keep the default "my" decl in the BytecodeCompiler.
            BytecodeCompiler compiler = new BytecodeCompiler(
                    evalFileName,
                    sourceLine,
                    errorUtil,
                    adjustedRegistry  // Pass adjusted registry for variable capture
            );
            evalCode = compiler.compile(ast, ctx);  // Pass ctx for context propagation
            if (RuntimeCode.inspectsStringEvalOptrees()) {
                evalCode.cvOptree = CvOptree.fromMainBody(ast, errorUtil);
            }
            compiledSuccessfully = true;
            // Keep the package resolved while parsing this particular eval on its
            // frame.  Eval filenames are only `(eval N)` and are reused by other
            // source files, so the global source mapper cannot identify this eval
            // when caller() later formats an interpreter stack.
            evalCode.packageName = symbolTable.getCurrentPackage();

            evalTrace("EvalStringHandler compiled bytecodeLen=" + (evalCode != null ? evalCode.bytecode.length : -1) +
                    " src=" + (evalCode != null ? evalCode.sourceName : "null"));
            if (RuntimeCode.isDisassemble()) {
                System.out.println(Disassemble.disassemble(evalCode));
            }

            // Step 4.5: Store source lines in debugger symbol table if $^P flags are set
            int debugFlags = GlobalVariable.getGlobalVariable(GlobalContext.encodeSpecialVar("P")).getInt();
            if (debugFlags != 0) {
                RuntimeCode.storeSourceLines(perlCode, evalFileName, ast, tokens, true);
            }

            // Step 5: Attach captured variables to eval'd code
            if (capturedVars.length > 0) {
                InterpretedCode compiledEvalCode = evalCode;
                evalCode = compiledEvalCode.withCapturedVars(capturedVars);
                compiledEvalCode.releaseCaptures();
                compiledEvalCode.clearPadConstantWeakRefs();
            } else if (currentCode != null && currentCode.capturedVars != null) {
                // Fallback: share captured variables from parent scope (nested evals)
                InterpretedCode compiledEvalCode = evalCode;
                evalCode = compiledEvalCode.withCapturedVars(currentCode.capturedVars);
                compiledEvalCode.releaseCaptures();
                compiledEvalCode.clearPadConstantWeakRefs();
            }

            // Compiler-only aliases and scope must be restored before another
            // compiler is admitted. Ordinary eval execution runs unlocked.
            deactivateEvalSeedAliases(seedAliases);
            if (compileTimeMutationScope != savedCurrentScope) {
                savedCurrentScope.copyFlagsFromPreservingStrictOptions(compileTimeMutationScope);
            }
            SpecialBlockParser.setCurrentScope(savedCurrentScope);
            compilationLock.close();

            // Step 6: Execute the compiled code.
            // IMPORTANT: Scope InterpreterState.currentPackage around eval execution.
            // currentPackage is a runtime-only field used by caller() — it does NOT
            // affect name resolution (which is fully compile-time). However, if the
            // eval contains SET_PACKAGE opcodes (e.g. "package Foo;"), those would
            // permanently mutate the caller's currentPackage without this scoping.
            // We use DynamicVariableManager (same mechanism as PUSH_PACKAGE/POP_LOCAL_LEVEL)
            // to save and restore it automatically.
            int pkgLevel = DynamicVariableManager.getLocalLevel();
            String savedPkg = InterpreterState.currentPackage.get().toString();
            DynamicVariableManager.pushLocalVariable(InterpreterState.currentPackage.get());
            InterpreterState.currentPackage.get().set(savedPkg);
            // eval STRING executes in the lexical context of its eval operator,
            // including the enclosing subroutine's aliased @_.  Sub::Quote uses
            // this deliberately: _clean_eval($source, \%captures) lets the
            // generated source retrieve its capture table through $_[1].
            // Starting the eval with a fresh empty array loses those arguments
            // and turns generated CODE publication into undef on the interpreter.
            RuntimeArray args = registers != null
                    && registers.length > 1
                    && registers[1] instanceof RuntimeArray callerArgs
                    ? callerArgs
                    : new RuntimeArray();
            RuntimeList result;
            // evalbytes compiles with the call site's lexical hints, but its
            // runtime body must observe the caller's dynamic %^H value.
            HintHashRegistry.restoreEvalbytesRuntimeHintHash(
                    isEvalbytes, activeHintHash, savedHintHash);
            RuntimeCode.incrementEvalDepthForCode(evalCode);
            RuntimeCode.pushActiveEvalSource(evalFileName, perlCode);
            try {
                result = RuntimeCode.resolveTailCalls(evalCode.apply(args, callContext), callContext);
                // A successful eval STRING clears a prior nested-eval error,
                // including when its final statement is an explicit return.
                GlobalVariable.setGlobalVariable("main::@", "");
            } finally {
                RuntimeCode.popActiveEvalSource();
                RuntimeCode.decrementEvalDepth();
                DynamicVariableManager.popToLocalLevel(pkgLevel);
            }
            evalTrace("EvalStringHandler exec ok ctx=" + callContext +
                    " resultScalar=" + (result != null ? result.scalar().toString() : "null") +
                    " resultBool=" + (result != null && result.scalar() != null && result.scalar().getBoolean()) +
                    " $@=" + GlobalVariable.getGlobalVariable("main::@"));
            return result;
        } catch (Exception e) {
            if (evalTokens != null && evalFileName != null) {
                RuntimeCode.storeSourceLines(perlCode, evalFileName, evalAst, evalTokens, false);
            }
            evalTrace("EvalStringHandler exec exception ctx=" + callContext + " ex=" + e.getClass().getSimpleName() + " msg=" + e.getMessage());
            WarnDie.catchEval(e);
            if (perlCode != null && perlCode.matches("(?s).*\\bUNITCHECK\\b.*")) {
                RuntimeScalar error = GlobalVariable.getGlobalVariable("main::@");
                String suffix = "UNITCHECK failed--call queue aborted.\n";
                String message = error.toString();
                if (!message.endsWith("\n")) message += "\n";
                if (!message.contains(suffix)) error.set(message + suffix);
            }
            // An eval STRING error returns undef in scalar context and an
            // empty list in list context.  Returning a list containing undef
            // makes `@result = eval 'die'` have one element, and breaks the
            // scalar count of `+() = eval ...` when this backend is selected.
            return new RuntimeList();
        } finally {
            if (evalCode != null) {
                evalCode.releaseCaptures();
                evalCode.clearPadConstantWeakRefs();
            }
            PerlLanguageProvider.COMPILE_LOCK.lock();
            try {
                deactivateEvalSeedAliases(seedAliases);
                if (compileTimeMutationScope != savedCurrentScope) {
                    savedCurrentScope.copyFlagsFromPreservingStrictOptions(compileTimeMutationScope);
                }
                // eval STRING inherits lexical source-decoding policy, but a
                // nested module compiled by that eval must not replace the
                // enclosing parser's use/no utf8 state with its own.  This is
                // observable when a BEGIN-time eval executes `use Module`.
                if (savedCurrentScopeUtf8) {
                    savedCurrentScope.enableStrictOption(Strict.HINT_UTF8);
                } else {
                    savedCurrentScope.disableStrictOption(Strict.HINT_UTF8);
                }
                if (compileTimeMutationScope != savedCurrentScope) {
                    if (savedMutationScopeUtf8) {
                        compileTimeMutationScope.enableStrictOption(Strict.HINT_UTF8);
                    } else {
                        compileTimeMutationScope.disableStrictOption(Strict.HINT_UTF8);
                    }
                }
                SpecialBlockParser.setCurrentScope(savedCurrentScope);
                HintHashRegistry.restoreHintHash(activeHintHash, savedHintHash);
                HintHashRegistry.setCallSiteHintHashId(savedCallSiteHintHashId);
            } finally {
                PerlLanguageProvider.COMPILE_LOCK.unlock();
                compilationLock.close();
            }
        }
        }
    }

    private static void configureEvalSourceOptions(CompilerOptions opts,
                                                   String perlCode,
                                                   int sourceType,
                                                   boolean isEvalbytes) {
        if (isEvalbytes) {
            if (RuntimeCode.shouldDecodeEvalbytesUtf8Source(perlCode)) {
                opts.isUnicodeSource = true;
            } else {
                opts.isEvalbytes = true;
            }
            return;
        }
        if (sourceType == RuntimeScalarType.BYTE_STRING) {
            opts.isByteStringSource = true;
            return;
        }
        if (perlCode == null) {
            return;
        }
        for (int i = 0; i < perlCode.length(); i++) {
            if (perlCode.charAt(i) > 127) {
                opts.isUnicodeSource = true;
                return;
            }
        }
    }

    /**
     * Evaluate a Perl string with explicit variable capture.
     * <p>
     * This version allows passing specific captured variables for the eval context.
     *
     * @param perlCode     The Perl code string to evaluate
     * @param capturedVars Variables to capture from outer scope
     * @param sourceName   Source name for error messages
     * @param sourceLine   Source line for error messages
     * @return RuntimeScalar result of evaluation (undef on error)
     */
    public static RuntimeScalar evalString(String perlCode,
                                           RuntimeBase[] capturedVars,
                                           String sourceName,
                                           int sourceLine) {
        try (PerlRuntime.Binding runtimeBinding = PerlRuntime.current().bind()) {
        PerlLanguageProvider.CompilationLockGuard compilationLock =
                PerlLanguageProvider.acquireCompilationLock();
        ScopedSymbolTable savedCurrentScope = SpecialBlockParser.getCurrentScope();
        ScopedSymbolTable compileTimeMutationScope = SpecialBlockParser.getCompileTimeMutationScope();
        InterpretedCode evalCode = null;
        try {
            // Clear $@ at start
            GlobalVariable.setGlobalVariable("main::@", "");

            // Parse the string
            Lexer lexer = new Lexer(perlCode);
            List<LexerToken> tokens = lexer.tokenize();

            // Generate a unique eval filename (see comment in evalStringList above)
            String evalFileName = RuntimeCode.getNextEvalFilename(sourceName);

            CompilerOptions opts = new CompilerOptions();
            opts.useInterpreter = RuntimeCode.isUseInterpreter();
            opts.fileName = evalFileName;
            configureEvalSourceOptions(opts, perlCode, RuntimeScalarType.STRING, false);
            ScopedSymbolTable symbolTable = new ScopedSymbolTable();

            // Add standard variables that are always available in eval context.
            // Without this, subs parsed inside the eval would fail strict vars
            // checks for @_ (same setup as the evalStringList overload).
            symbolTable.enterScope();
            symbolTable.addVariable("this", "", null);
            symbolTable.addVariable("@_", "our", null);
            symbolTable.addVariable("wantarray", "", null);

            ErrorMessageUtil errorUtil = new ErrorMessageUtil(evalFileName, tokens, perlCode);
            EmitterContext ctx = new EmitterContext(
                    new JavaClassInfo(),
                    symbolTable,
                    null, null,
                    RuntimeContextType.SCALAR,
                    false,
                    errorUtil,
                    opts,
                    null
            );

            Parser parser = new Parser(ctx, tokens);
            parser.parsingEvalString = true;
            Node ast;
            BHooksEndOfScope.beginFileLoad(evalFileName);
            try {
                ast = parser.parse();
            } finally {
                BHooksEndOfScope.endFileLoad(evalFileName);
            }

            // Transfer parse-time flags to the AST root so BytecodeCompiler can
            // skip analysis passes that aren't needed for this eval string.
            if (ast instanceof AbstractNode astNode) {
                if (parser.parsedGoto)        astNode.setAnnotation("hasGoto", true);
                if (parser.parsedLabels)      astNode.setAnnotation("hasLabels", true);
                if (parser.parsedDefer)       astNode.setAnnotation("hasDefer", true);
                if (parser.parsedGiven)       astNode.setAnnotation("hasGiven", true);
                if (parser.parsedEvalOrRegex) astNode.setAnnotation("hasEvalOrRegex", true);
                if (parser.parsedNamedSub)    astNode.setAnnotation("hasNamedSub", true);
            }

            // Compile to bytecode.
            // IMPORTANT: Do NOT call compiler.setCompilePackage() here — same reason as the
            // first evalString overload above: it corrupts die/warn location baking.
            BytecodeCompiler compiler = new BytecodeCompiler(
                    evalFileName,
                    sourceLine,
                    errorUtil
            );
            evalCode = compiler.compile(ast, ctx);  // Pass ctx for context propagation
            if (RuntimeCode.inspectsStringEvalOptrees()) {
                evalCode.cvOptree = CvOptree.fromMainBody(ast, errorUtil);
            }
            if (RuntimeCode.isDisassemble()) {
                System.out.println(Disassemble.disassemble(evalCode));
            }

            // Store source lines in debugger symbol table if $^P flags are set
            int debugFlags = GlobalVariable.getGlobalVariable(GlobalContext.encodeSpecialVar("P")).getInt();
            if (debugFlags != 0) {
                RuntimeCode.storeSourceLines(perlCode, evalFileName, ast, tokens);
            }

            // Attach captured variables
            InterpretedCode compiledEvalCode = evalCode;
            evalCode = compiledEvalCode.withCapturedVars(capturedVars);
            compiledEvalCode.releaseCaptures();
            compiledEvalCode.clearPadConstantWeakRefs();

            if (compileTimeMutationScope != savedCurrentScope) {
                savedCurrentScope.copyFlagsFromPreservingStrictOptions(compileTimeMutationScope);
            }
            SpecialBlockParser.setCurrentScope(savedCurrentScope);
            compilationLock.close();

            // Scope currentPackage around eval — see Step 6 comment in evalStringHelper above.
            int pkgLevel = DynamicVariableManager.getLocalLevel();
            String savedPkg = InterpreterState.currentPackage.get().toString();
            DynamicVariableManager.pushLocalVariable(InterpreterState.currentPackage.get());
            InterpreterState.currentPackage.get().set(savedPkg);
            RuntimeArray args = new RuntimeArray();
            RuntimeList result;
            RuntimeCode.incrementEvalDepthForCode(evalCode);
            try {
                result = RuntimeCode.resolveTailCalls(
                        evalCode.apply(args, RuntimeContextType.SCALAR), RuntimeContextType.SCALAR);
                GlobalVariable.setGlobalVariable("main::@", "");
            } finally {
                RuntimeCode.decrementEvalDepth();
                DynamicVariableManager.popToLocalLevel(pkgLevel);
            }

            return result.scalar();

        } catch (Exception e) {
            WarnDie.catchEval(e);
            return RuntimeScalarCache.scalarUndef;
        } finally {
            if (evalCode != null) {
                evalCode.releaseCaptures();
                evalCode.clearPadConstantWeakRefs();
            }
            PerlLanguageProvider.COMPILE_LOCK.lock();
            try {
                if (compileTimeMutationScope != savedCurrentScope) {
                    savedCurrentScope.copyFlagsFromPreservingStrictOptions(compileTimeMutationScope);
                }
                SpecialBlockParser.setCurrentScope(savedCurrentScope);
            } finally {
                PerlLanguageProvider.COMPILE_LOCK.unlock();
                compilationLock.close();
            }
        }
        }
    }

    /**
     * Detect which variables from outer scope are referenced in eval string.
     * <p>
     * This is used for proper variable capture (similar to closure analysis).
     * TODO: Implement proper lexical variable detection from AST
     *
     * @param ast The parsed AST
     * @return Map of variable names to their types
     */
    private static Map<String, String> detectCapturedVariables(Node ast) {
        // TODO: Use VariableCollectorVisitor or similar to detect:
        // - Lexical variables referenced from outer scope
        // - Package variables accessed
        // For now, return empty map
        return new HashMap<>();
    }
}
