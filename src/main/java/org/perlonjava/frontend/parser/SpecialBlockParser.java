package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.backend.bytecode.VariableCollectorVisitor;
import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.backend.jvm.EmitterMethodCreator;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.perlmodule.FilterUtilCall;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Stack;

import static org.perlonjava.runtime.runtimetypes.GlobalContext.GLOBAL_PHASE;
import static org.perlonjava.runtime.runtimetypes.SpecialBlock.*;

/**
 * The SpecialBlockParser class is responsible for parsing and executing special blocks
 * in Perl scripts, such as BEGIN, END, INIT, CHECK, and UNITCHECK blocks.
 */
public class SpecialBlockParser {
    private static final ThreadLocal<Deque<ActiveBeginSource>> activeBeginSources =
            ThreadLocal.withInitial(ArrayDeque::new);

    /** Whether a user BEGIN body is currently executing during compilation. */
    public static boolean isExecutingBeginBlock() {
        return !activeBeginSources.get().isEmpty();
    }

    /** Whether the reported caller location belongs to an active user BEGIN body. */
    public static boolean isExecutingBeginCallSite(String fileName, String lineText) {
        if (fileName == null || lineText == null) return false;
        int line;
        try {
            line = Integer.parseInt(lineText);
        } catch (NumberFormatException ignored) {
            return false;
        }
        Deque<ActiveBeginSource> sources = activeBeginSources.get();
        if (sources.isEmpty()) return false;
        ActiveBeginSource source = sources.peek();
        return source.fileName() != null && source.fileName().equals(fileName)
                && line >= source.firstLine() && line <= source.lastLine();
    }

    private static void enterBeginBlock(Parser parser, Node block,
                                        LineDirectiveLocation callerLocation, int endTokenIndex) {
        ErrorMessageUtil.SourceLocation start =
                parser.ctx.errorUtil.getSourceLocationAccurate(block.getIndex());
        ErrorMessageUtil.SourceLocation end =
                parser.ctx.errorUtil.getSourceLocationAccurate(endTokenIndex);
        String fileName = callerLocation != null ? callerLocation.fileName() : start.fileName();
        int firstLine = callerLocation != null ? callerLocation.lineNumber() : start.lineNumber();
        int lastLine = callerLocation != null ? callerLocation.lineNumber() : end.lineNumber();
        activeBeginSources.get().push(new ActiveBeginSource(fileName, firstLine, lastLine));
    }

    private static void exitBeginBlock() {
        Deque<ActiveBeginSource> sources = activeBeginSources.get();
        if (!sources.isEmpty()) sources.pop();
        if (sources.isEmpty()) activeBeginSources.remove();
    }

    private static ScopedSymbolTable symbolTable = new ScopedSymbolTable();

    /**
     * The enclosing parser scope that a running BEGIN/use callback is allowed
     * to mutate. executePerlAST compiles the BEGIN wrapper with a snapshot, so
     * compiler-facing XS replacements must not add declarations to that
     * disposable snapshot.
     */
    private static final ThreadLocal<Deque<ScopedSymbolTable>> compileTimeMutationScopes =
            ThreadLocal.withInitial(ArrayDeque::new);
    private static final class CompileTimePragmaMutation {
        final ScopedSymbolTable scope;
        final Parser activeParser;
        Boolean utf8Enabled;
        boolean autoboxApplied;

        CompileTimePragmaMutation(ScopedSymbolTable scope) {
            this.scope = scope;
            this.activeParser = ParserExtensionRegistry.getActiveParser();
        }
    }

    private static final ThreadLocal<Deque<CompileTimePragmaMutation>> compileTimePragmaMutationScopes =
            ThreadLocal.withInitial(ArrayDeque::new);

    private static ScopedSymbolTable.FastStack<BitSet> cloneBitSetStack(ScopedSymbolTable.FastStack<BitSet> source) {
        ScopedSymbolTable.FastStack<BitSet> copy = new ScopedSymbolTable.FastStack<>();
        for (int i = 0; i < source.size(); i++) {
            copy.push((BitSet) source.get(i).clone());
        }
        return copy;
    }

    private static ScopedSymbolTable.FastStack<Integer> cloneIntegerStack(ScopedSymbolTable.FastStack<Integer> source) {
        ScopedSymbolTable.FastStack<Integer> copy = new ScopedSymbolTable.FastStack<>();
        for (int i = 0; i < source.size(); i++) {
            copy.push(source.get(i));
        }
        return copy;
    }

    private static <T> void restoreStack(ScopedSymbolTable.FastStack<T> target, ScopedSymbolTable.FastStack<T> source) {
        target.clear();
        for (int i = 0; i < source.size(); i++) {
            target.push(source.get(i));
        }
    }

    public static ScopedSymbolTable getCurrentScope() {
        return symbolTable;
    }

    /** Return runtime hint flags, preserving eval's active caller hint context. */
    public static int runtimeStrictOptions(ScopedSymbolTable scope, boolean parsingEvalString) {
        int activeHints = scope.getStrictOptions();
        if (parsingEvalString) return activeHints;
        int outerHints = scope.strictOptionsStack.get(0);
        return (activeHints & ~Strict.HINT_LOCALIZE_HH)
                | (outerHints & Strict.HINT_LOCALIZE_HH);
    }

    public static ScopedSymbolTable getCompileTimeMutationScope() {
        Deque<ScopedSymbolTable> scopes = compileTimeMutationScopes.get();
        return scopes.isEmpty() ? symbolTable : scopes.peek();
    }

    /** Return the lexical source scope targeted by an active module import. */
    public static ScopedSymbolTable getCompileTimePragmaMutationScope() {
        Deque<CompileTimePragmaMutation> scopes = compileTimePragmaMutationScopes.get();
        return scopes.isEmpty() ? symbolTable : scopes.peek().scope;
    }

    /** Route pragma writes made inside an import method to the importing scope. */
    public static void pushCompileTimePragmaMutationScope(ScopedSymbolTable scope) {
        compileTimePragmaMutationScopes.get().push(new CompileTimePragmaMutation(scope));
    }

    /** Retain an indirect utf8 import until its enclosing module import returns. */
    public static void recordCompileTimePragmaUtf8Mutation(boolean enabled) {
        Deque<CompileTimePragmaMutation> scopes = compileTimePragmaMutationScopes.get();
        if (!scopes.isEmpty()) {
            scopes.peek().utf8Enabled = enabled;
        }
    }

    /** Mark autobox as applied and return the lexical scope of its enclosing import. */
    static ScopedSymbolTable markAutoboxPragmaMutation() {
        CompileTimePragmaMutation mutation = compileTimePragmaMutationScopes.get().peek();
        // A BEGIN in a file required by this import has its own source scope.
        if (mutation == null || mutation.activeParser != ParserExtensionRegistry.getActiveParser()) {
            return null;
        }
        mutation.autoboxApplied = true;
        return mutation.scope;
    }

    /** End the import-site boundary and report whether it applied autobox bindings. */
    public static boolean popCompileTimePragmaMutationScope() {
        Deque<CompileTimePragmaMutation> scopes = compileTimePragmaMutationScopes.get();
        if (scopes.isEmpty()) {
            throw new IllegalStateException("No compile-time pragma mutation scope to pop");
        }
        CompileTimePragmaMutation mutation = scopes.pop();
        if (mutation.utf8Enabled != null) {
            if (mutation.utf8Enabled) {
                mutation.scope.enableStrictOption(
                        org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);
            } else {
                mutation.scope.disableStrictOption(
                        org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);
            }
        }
        if (scopes.isEmpty()) {
            compileTimePragmaMutationScopes.remove();
        }
        return mutation.autoboxApplied;
    }

    /**
     * Establish the symbol table owned by a compilation unit as the target for
     * compile-time pragma mutations. Nested files can be compiled while an
     * enclosing BEGIN/use callback is active; their pragmas must stay in the
     * nested file instead of propagating into the caller's compilation.
     */
    public static void pushCompileTimeMutationScope(ScopedSymbolTable scope) {
        compileTimeMutationScopes.get().push(scope);
    }

    /** Remove the compilation-unit boundary established by {@link #pushCompileTimeMutationScope}. */
    public static void popCompileTimeMutationScope() {
        Deque<ScopedSymbolTable> scopes = compileTimeMutationScopes.get();
        if (scopes.isEmpty()) {
            throw new IllegalStateException("No compile-time mutation scope to pop");
        }
        scopes.pop();
        if (scopes.isEmpty()) {
            compileTimeMutationScopes.remove();
        }
    }

    /** Whether a BEGIN block or use/no import is currently executing. */
    public static boolean isCompileTimeCodeRunning() {
        return !compileTimeMutationScopes.get().isEmpty();
    }

    public static void setCurrentScope(ScopedSymbolTable st) {
        symbolTable = st;
    }

    /** Reset parser-global BEGIN/use state between top-level programs. */
    public static void resetTopLevelState() {
        symbolTable = new ScopedSymbolTable();
        compileTimeMutationScopes.remove();
        compileTimePragmaMutationScopes.remove();
    }

    /**
     * Parses a special block.
     *
     * @param parser The parser instance to use for parsing.
     * @return A Node representing "undef".
     */
    static Node parseSpecialBlock(Parser parser) {
        // Consume the block name token
        String blockName = TokenUtils.consume(parser).text;

        // A phaser declaration may carry a prototype syntactically, but Perl
        // ignores it and warns instead of treating the parentheses as a call.
        if (TokenUtils.peek(parser).text.equals("(")) {
            StringParser.parseRawString(parser, "q");
            String warning = "Prototype on " + blockName + " block ignored"
                    + parser.ctx.errorUtil.warningLocation(parser.tokenIndex) + ".\n";
            parser.recordSpecialBlockPrototypeWarning(warning);
            WarnDie.warn(
                    new RuntimeScalar("Prototype on " + blockName + " block ignored"),
                    new RuntimeScalar(parser.ctx.errorUtil.warningLocation(parser.tokenIndex)));
        }

        boolean unitClassAdjust = "ADJUST".equals(blockName)
                && !parser.isInClassBlock
                && parser.ctx.symbolTable.currentPackageIsClass();
        boolean classAdjust = "ADJUST".equals(blockName)
                && (parser.isInClassBlock || unitClassAdjust);
        boolean classBuild = "BUILD".equals(blockName) && parser.isInClassBlock;
        boolean classAdjustParams = "ADJUSTPARAMS".equals(blockName) && parser.isInClassBlock;

        // ADJUST blocks are also valid after a unit-class declaration, where
        // the package itself remains in class context without a braced body.
        if ("ADJUST".equals(blockName) && !parser.isInClassBlock && !unitClassAdjust) {
            throw new PerlCompilerException(parser.tokenIndex,
                    "ADJUST blocks are only allowed inside class blocks", parser.ctx.errorUtil);
        }
        if ("ADJUSTPARAMS".equals(blockName) && !classAdjustParams) {
            throw new PerlCompilerException(parser.tokenIndex,
                    "ADJUSTPARAMS blocks are only allowed inside class blocks", parser.ctx.errorUtil);
        }

        boolean wasInMethod = parser.isInMethod;
        int adjustScopeIndex = -1;
        ListNode adjustSignature = null;
        if (classAdjust || classBuild) {
            parser.isInMethod = true;
            // Register $self in a scope so the parse-time strict vars check
            // can find it inside ADJUST block bodies.
            adjustScopeIndex = parser.ctx.symbolTable.enterScope();
            parser.ctx.symbolTable.addVariable("$self", "my", null);
        }
        if (classAdjust && TokenUtils.peek(parser).text.equals(":")) {
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ":");
            TokenUtils.consume(parser, LexerTokenType.IDENTIFIER, "params");
            adjustSignature = SignatureParser.parseSignature(parser, "ADJUST", false);
            if ((Integer) adjustSignature.getAnnotation("signaturePositionalCount") != 0
                    || "@".equals(adjustSignature.getAnnotation("signatureSlurpySigil"))) {
                throw new PerlCompilerException(parser.tokenIndex,
                        "Object::Pad ADJUST :params supports named parameters and a slurpy hash only",
                        parser.ctx.errorUtil);
            }
            @SuppressWarnings("unchecked")
            List<String> parameterNames = (List<String>) adjustSignature.getAnnotation("signatureNamedParams");
            for (String parameterName : parameterNames) {
                FieldRegistry.registerParameterName(parser.ctx.symbolTable.getCurrentPackage(), parameterName);
            }
        }

        // Consume the opening brace '{'
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        int blockBodyStart = parser.tokenIndex;

        // Special blocks introduce a lexical compile-time scope for %^H just
        // like ordinary blocks.  In particular, modules can install a guard
        // object in %^H from BEGIN and rely on its DESTROY method when the
        // special block ends.
        HintHashRegistry.enterScope();
        int deferredHintScopeIndex = -1;
        if ("CHECK".equals(blockName)) {
            // CHECK is compiled while its containing lexical block is still
            // active, but runs after that block has ended. Keep the parent
            // hints while compiling it, but take the %^H localization bit
            // from the compilation unit's outer scope.
            deferredHintScopeIndex = parser.ctx.symbolTable.enterScope();
            parser.ctx.symbolTable.setStrictOptions(
                    runtimeStrictOptions(parser.ctx.symbolTable, parser.parsingEvalString));
        }
        BlockNode block;
        try {
            // Parse the block content
            block = ParseBlock.parseBlock(parser);
            if ("ADJUST".equals(blockName)) {
                warnReturnFromAdjust(parser, blockBodyStart, parser.tokenIndex);
            }

            // Restore the isInMethod flag and exit ADJUST scope
            if (adjustScopeIndex >= 0) {
                parser.ctx.symbolTable.exitScope(adjustScopeIndex);
            }
            parser.isInMethod = wasInMethod;

            // Consume the closing brace '}'
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

            // Before executing BEGIN blocks, process any pending heredocs.
        // This handles cases like: BEGIN { eval <<'END' } ... \n heredoc content \n END
        // The heredoc content comes after the newline, but BEGIN must execute immediately.
        // We need to fill in the heredoc content before BEGIN tries to use it.
            if ("BEGIN".equals(blockName) && !parser.getHeredocNodes().isEmpty()) {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("HEREDOC_BEGIN_FIX: Found " + parser.getHeredocNodes().size() + " pending heredocs after BEGIN block");
            int savedIndex = parser.tokenIndex;
            // Find the next NEWLINE token
            int newlineIndex = -1;
            for (int i = savedIndex; i < parser.tokens.size(); i++) {
                if (parser.tokens.get(i).type == LexerTokenType.NEWLINE) {
                    newlineIndex = i;
                    break;
                }
            }
            if (newlineIndex >= 0) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("HEREDOC_BEGIN_FIX: Processing at newlineIndex=" + newlineIndex + ", will skip to after heredocs");
                // Temporarily advance to the newline to process heredocs
                parser.tokenIndex = newlineIndex;
                ParseHeredoc.parseHeredocAfterNewline(parser);
                // Save where to skip to when we later encounter this specific newline
                parser.heredocSkipToIndex = parser.tokenIndex;
                parser.heredocNewlineIndex = newlineIndex;
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("HEREDOC_BEGIN_FIX: Set heredocSkipToIndex=" + parser.heredocSkipToIndex + ", heredocNewlineIndex=" + newlineIndex);
                // Restore tokenIndex to continue parsing from after the '}'
                parser.tokenIndex = savedIndex;
            }
            }

        // ADJUST blocks in class context are not executed at parse time
        // They are compiled as anonymous subs and stored for the constructor
        if (classAdjustParams) {
            SubroutineNode adjustParamsSub = new SubroutineNode(
                    null, null, null, block, false, parser.tokenIndex);
            adjustParamsSub.setAnnotation("classAdjustParamsBlock", Boolean.TRUE);
            block.setAnnotation("classAdjustParamsBlock", Boolean.TRUE);
            parser.classAdjustParamsBlocks.add(adjustParamsSub);
            return adjustParamsSub;
        }

        if (("ADJUST".equals(blockName) && (parser.isInClassBlock || unitClassAdjust)) || classBuild) {

            // Create an anonymous sub that captures lexical variables
            SubroutineNode adjustSub = new SubroutineNode(
                    null,  // anonymous
                    null,  // no prototype
                    null,  // no attributes
                    block,
                    false,
                    parser.tokenIndex);
            String annotation = classBuild ? "classBuildBlock" : "classAdjustBlock";
            adjustSub.setAnnotation(annotation, Boolean.TRUE);
            block.setAnnotation(annotation, Boolean.TRUE);
            if (adjustSignature != null) {
                @SuppressWarnings("unchecked")
                List<String> parameterNames = (List<String>) adjustSignature.getAnnotation("signatureNamedParams");
                adjustSub.setAnnotation("classAdjustParams", parameterNames);
                @SuppressWarnings("unchecked")
                List<String> requiredParameterNames =
                        (List<String>) adjustSignature.getAnnotation("signatureRequiredNamedParams");
                adjustSub.setAnnotation("classAdjustRequiredParams", requiredParameterNames);
                adjustSub.setAnnotation("classAdjustSlurpyHash",
                        "%".equals(adjustSignature.getAnnotation("signatureSlurpySigil")));
            }

            // The class transformer invokes BUILD/ADJUST with the instance as
            // the first argument. Bind it in the generated subroutine itself:
            // the parser's temporary $self declaration only supports parsing
            // field references, and is no longer in scope when deferred
            // subroutine bodies are compiled (notably through eval STRING).
            ListNode selfDeclaration = new ListNode(0);
            selfDeclaration.elements.add(new OperatorNode("my",
                    new OperatorNode("$", new IdentifierNode("self", parser.tokenIndex),
                            parser.tokenIndex), parser.tokenIndex));
            OperatorNode shiftSelf = new OperatorNode("shift",
                    new OperatorNode("@", new IdentifierNode("_", parser.tokenIndex),
                            parser.tokenIndex), parser.tokenIndex);
            block.elements.addFirst(new BinaryOperatorNode("=", selfDeclaration,
                    shiftSelf, parser.tokenIndex));
            if (adjustSignature != null) {
                block.elements.addAll(1, adjustSignature.elements);
            }

            if (classBuild) {
                parser.classBuildBlocks.add(adjustSub);
                return adjustSub;
            }

            if (parser.isInClassBlock) {
                // A braced class hasn't generated its constructor yet.
                parser.classAdjustBlocks.add(adjustSub);
                return adjustSub;
            }

            String className = parser.ctx.symbolTable.getCurrentPackage();
            List<Node> adjustBlocks = parser.unitClassAdjustBlocks.computeIfAbsent(
                    className, ignored -> new ArrayList<>());
            adjustBlocks.add(adjustSub);
            List<OperatorNode> fields = parser.unitClassFields.computeIfAbsent(
                    className, ignored -> new ArrayList<>());
            FieldRegistry.registerGeneratedConstructor(className);
            SubroutineNode constructor = ClassTransformer.generateUnitClassConstructor(
                    fields, className, adjustBlocks);
            SubroutineParser.handleNamedSubWithFilter(parser, constructor.name,
                    constructor.prototype, constructor.attributes,
                    (BlockNode) constructor.block, true, null);
            return adjustSub;
        }

        boolean evalBeginBlock = "BEGIN".equals(blockName) && parser.parsingEvalString;
        if ("BEGIN".equals(blockName)) {
            RuntimeCode.checkNestedEvalBeginLimit(parser.parsingEvalString);
        }

        // Module::Install::DSL historically creates INIT from an eval inside
        // BEGIN.  Perl treats that one phaser as BEGIN so old installers can
        // bootstrap before runtime starts.
        if (evalBeginBlock) RuntimeCode.enterEvalBeginExecution();
        try {
            if ("INIT".equals(blockName) && parser.parsingEvalString
                    && "START".equals(GlobalVariable.getGlobalVariable(GLOBAL_PHASE).toString())
                    && "Module::Install::DSL".equals(parser.ctx.symbolTable.getCurrentPackage())) {
                WarnDie.warn(
                        new RuntimeScalar("Treating Module::Install::DSL::INIT block as BEGIN block as workaround"),
                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(parser.tokenIndex)));
                runSpecialBlock(parser, "BEGIN", block);
            } else {
                // Execute other special blocks normally
                runSpecialBlock(parser, blockName, block);
            }
        } finally {
            if (evalBeginBlock) RuntimeCode.exitEvalBeginExecution();
        }
        } finally {
            HintHashRegistry.exitSpecialBlockScope();
            if (deferredHintScopeIndex >= 0) {
                parser.ctx.symbolTable.exitScope(deferredHintScopeIndex);
            }
        }

        // After a BEGIN block runs, propagate any compile-time state changes the
        // block made (e.g. `BEGIN { unimport warnings qw(File::Find) }`) to the
        // surrounding lexical scope at runtime, the same way `parseUseDeclaration`
        // does for `use`/`no` statements. Without this, a BEGIN block that calls
        // `warnings::unimport` (or any pragma `unimport`) would set lastScopeId
        // but never emit `local ${^WARNING_SCOPE} = N`, so warnings::warnif would
        // not honor the suppression at runtime.
        if ("BEGIN".equals(blockName)) {
            // Source filters may be installed by code inside an explicit
            // BEGIN block (B::Hooks::AtRuntime uses this to inject callbacks
            // at the precise transition from compile time to runtime).
            if (FilterUtilCall.wasFilterInstalled()) {
                StatementParser.applySourceFilterToRemainingTokens(parser);
            }
            int warningScopeId = WarningFlags.getLastScopeId();
            WarningFlags.clearLastScopeId();
            if (warningScopeId > 0) {
                parser.parsedLocal = true;
            }

            java.util.BitSet fatalFlags = (java.util.BitSet) parser.ctx.symbolTable.warningFatalStack.peek().clone();
            java.util.BitSet disabledFlags = (java.util.BitSet) parser.ctx.symbolTable.warningDisabledStack.peek().clone();
            int hintHashSnapshotId = HintHashRegistry.snapshotCurrentHintHash();
            CompilerFlagNode flagNode = new CompilerFlagNode(
                    (java.util.BitSet) parser.ctx.symbolTable.warningFlagsStack.peek().clone(),
                    fatalFlags,
                    disabledFlags,
                    parser.ctx.symbolTable.featureFlagsStack.peek(),
                    runtimeStrictOptions(parser.ctx.symbolTable, parser.parsingEvalString),
                    warningScopeId,
                    hintHashSnapshotId,
                    parser.tokenIndex);
            // Emit the flag node even when the snapshot is empty.  A BEGIN
            // block may have deleted the last %^H key; the runtime must see
            // snapshot ID 0 rather than retain the previous call-site ID.
            return flagNode;
        }

        // Return an undefined operator node marked as compile-time-only
        // so it doesn't affect the file's return value
        OperatorNode result = new OperatorNode("undef", null, parser.tokenIndex);
        result.setAnnotation("compileTimeOnly", true);
        return result;
    }

    private static void warnReturnFromAdjust(Parser parser, int startIndex, int endIndex) {
        for (int index = startIndex; index < endIndex && index < parser.tokens.size(); index++) {
            LexerToken token = parser.tokens.get(index);
            if (token.type == LexerTokenType.IDENTIFIER && "return".equals(token.text)) {
                String warning = "Using return to leave an ADJUST phaser is discouraged and will be removed in a later version";
                WarnDie.warn(new RuntimeScalar(warning),
                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(index)));
                return;
            }
        }
    }

    /**
     * Executes a special block with the given block phase and block AST.
     * Uses VOID context by default.
     *
     * @param parser     The parser instance.
     * @param blockPhase The phase of the block (e.g., BEGIN, END).
     * @param block      The block AST to execute.
     * @return A RuntimeList containing the result of the execution.
     */
    static RuntimeList runSpecialBlock(Parser parser, String blockPhase, Node block) {
        return runSpecialBlock(parser, blockPhase, block, RuntimeContextType.VOID);
    }

    /**
     * Executes a special block with the given block phase, block AST, and context.
     *
     * @param parser      The parser instance.
     * @param blockPhase  The phase of the block (e.g., BEGIN, END).
     * @param block       The block AST to execute.
     * @param contextType The context to use for execution (VOID, SCALAR, LIST).
     * @return A RuntimeList containing the result of the execution.
     */
    static RuntimeList runSpecialBlock(Parser parser, String blockPhase, Node block, int contextType) {
        int tokenIndex = parser.tokenIndex;
        LineDirectiveLocation callerLocation = blockPhase.equals("BEGIN")
                ? lineDirectiveLocation(parser, block.getIndex(), tokenIndex)
                : null;

        // Create AST nodes for setting up the capture variables and package declaration
        List<Node> nodes = new ArrayList<>();

        if (block instanceof BlockNode blockNode) {
            // Emit as first operation inside the block: local ${^GLOBAL_PHASE} = "BEGIN"
            String phaseName = blockPhase.equals("BEGIN") || blockPhase.equals("UNITCHECK")
                    ? "START"
                    : blockPhase;
            blockNode.elements.addFirst(
                    new BinaryOperatorNode("=",
                            new OperatorNode("local",
                                    new OperatorNode("$",
                                            new IdentifierNode(GLOBAL_PHASE, tokenIndex),
                                            tokenIndex),
                                    tokenIndex),
                            new StringNode(phaseName, tokenIndex),
                            tokenIndex));
        }

        // Declare capture variables
        Map<Integer, SymbolTable.SymbolEntry> outerVars = parser.ctx.symbolTable.getAllVisibleVariables();
        Set<String> usedVars = new HashSet<>();
        VariableCollectorVisitor collector = new VariableCollectorVisitor(usedVars);
        block.accept(collector);
        boolean captureAllVisibleVariables = collector.requiresAllRuntimeLexicals();
        for (SymbolTable.SymbolEntry entry : outerVars.values()) {
            if (!entry.name().equals("@_") && !entry.decl().isEmpty()) {
                // Skip lexical subs (entries starting with &) - they are stored as hidden variables
                // and don't need to be captured in BEGIN blocks
                if (entry.name().startsWith("&")) {
                    continue;
                }
                if (entry.decl().equals("field") || entry.name().isEmpty()
                        || "$@%*".indexOf(entry.name().charAt(0)) < 0) {
                    continue;
                }
                if (!captureAllVisibleVariables && !usedVars.contains(entry.name())) {
                    continue;
                }

                String packageName;
                boolean isFromOuterScope = false;
                if (entry.decl().equals("our")) {
                    // "our" variable lives in a Perl package
                    packageName = entry.perlPackage();
                    // Emit: package PKG
                    nodes.add(
                            new OperatorNode("package",
                                    new IdentifierNode(packageName, tokenIndex), tokenIndex));
                } else {
                    if (!"BEGIN".equals(blockPhase) && entry.name().startsWith("$")) {
                        parser.noteDeferredPhaserCapture(entry);
                    }
                    OperatorNode ast = entry.ast();
                    isFromOuterScope = ast == null || RuntimeCode.evalBeginIds().containsKey(ast);
                    int beginId = RuntimeCode.evalBeginId(entry);
                    packageName = PersistentVariable.beginPackage(beginId);
                    // Emit: package BEGIN_PKG
                    nodes.add(
                            new OperatorNode("package",
                                    new IdentifierNode(packageName, tokenIndex), tokenIndex));
                }
                // CLEAN FIX: For eval STRING, make special globals aliases to closed variables
                // This allows BEGIN blocks to access outer lexical variables with their runtime values.
                //
                // In perl5: my @arr = qw(a b); eval q{ BEGIN { say @arr } };  # prints: a b
                // The special global BEGIN_PKG::@arr is an ALIAS to the closed @arr variable.
                //
                // Implementation: Set the global variable to reference the same runtime object.
                // Only alias if the variable is from the outer (eval) scope, NOT if it's a newly
                // declared variable in the current compilation unit that just happens to share
                // the same name.
                if (!entry.decl().equals("our") && isFromOuterScope) {
                    RuntimeCode.EvalRuntimeContext evalCtx = RuntimeCode.getEvalRuntimeContext();
                    if (evalCtx != null) {
                        Object runtimeValue = evalCtx.getRuntimeValue(entry.name());
                        if (runtimeValue != null) {
                            // Create alias: set special global to reference the runtime object
                            // IMPORTANT: Global variable keys do NOT include the sigil
                            // entry.name() is "@arr" but the key should be "packageName::arr"
                            String varNameWithoutSigil = entry.name().substring(1);  // Remove the sigil
                            String fullName = packageName + "::" + varNameWithoutSigil;

                            // Put in the appropriate global map based on variable type
                            if (runtimeValue instanceof RuntimeArray) {
                                GlobalVariable.globalArrays.put(fullName, (RuntimeArray) runtimeValue);
                                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("BEGIN block: Aliased array " + fullName);
                            } else if (runtimeValue instanceof RuntimeHash) {
                                GlobalVariable.globalHashes.put(fullName, (RuntimeHash) runtimeValue);
                                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("BEGIN block: Aliased hash " + fullName);
                            } else if (runtimeValue instanceof RuntimeScalar) {
                                GlobalVariable.scalarSlots().put(fullName, (RuntimeScalar) runtimeValue);
                                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("BEGIN block: Aliased scalar " + fullName);
                            }
                        }
                    }
                }

                // Emit: our $var
                // When we've aliased the variable above, the "our" declaration will fetch the
                // existing global (our alias) instead of creating a new empty one.
                nodes.add(
                        new OperatorNode(
                                "our",
                                new OperatorNode(
                                        entry.name().substring(0, 1),
                                        new IdentifierNode(entry.name().substring(1), tokenIndex),
                                        tokenIndex),
                                tokenIndex));
            }
        }
        // Emit: package PKG
        nodes.add(
                new OperatorNode("package",
                        new IdentifierNode(
                                parser.ctx.symbolTable.getCurrentPackage(), tokenIndex), tokenIndex));

        SubroutineNode anonSub =
                new SubroutineNode(
                        null,
                        null,
                        null,
                        block,
                        false,
                        tokenIndex);

        if (blockPhase.equals("BEGIN")) {
            // BEGIN - execute immediately
            BinaryOperatorNode invokeBegin = new BinaryOperatorNode(
                    "->",
                    anonSub,
                    new ListNode(tokenIndex),
                    tokenIndex);
            nodes.add(invokeBegin);
        } else {
            // Not BEGIN - return a sub to execute later
            nodes.add(anonSub);
        }

        CompilerOptions parsedArgs = parser.ctx.compilerOptions.clone();
        parsedArgs.compileOnly = false; // Special blocks are always run
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Special block captures " + parser.ctx.symbolTable.getAllVisibleVariables());
        RuntimeList result;
        boolean preserveCallerPragmas = !blockPhase.equals("BEGIN");
        ScopedSymbolTable.FastStack<BitSet> savedWarningFlagsStack = null;
        ScopedSymbolTable.FastStack<BitSet> savedWarningFatalStack = null;
        ScopedSymbolTable.FastStack<BitSet> savedWarningDisabledStack = null;
        ScopedSymbolTable.FastStack<Integer> savedFeatureFlagsStack = null;
        ScopedSymbolTable.FastStack<Integer> savedStrictOptionsStack = null;
        if (preserveCallerPragmas) {
            savedWarningFlagsStack = cloneBitSetStack(parser.ctx.symbolTable.warningFlagsStack);
            savedWarningFatalStack = cloneBitSetStack(parser.ctx.symbolTable.warningFatalStack);
            savedWarningDisabledStack = cloneBitSetStack(parser.ctx.symbolTable.warningDisabledStack);
            savedFeatureFlagsStack = cloneIntegerStack(parser.ctx.symbolTable.featureFlagsStack);
            savedStrictOptionsStack = cloneIntegerStack(parser.ctx.symbolTable.strictOptionsStack);
        }
        try {
            setCurrentScope(parser.ctx.symbolTable);
            compileTimeMutationScopes.get().push(parser.ctx.symbolTable);
            // Mark wrapper infrastructure nodes to skip DEBUG opcodes and source location mapping.
            // Skip all nodes EXCEPT the last one (the actual ->() call or anon sub).
            // The last node needs source location mapping so that caller() inside BEGIN blocks
            // sees the correct package (after the "package Foo;" node has taken effect).
            for (int i = 0; i < nodes.size() - 1; i++) {
                Node n = nodes.get(i);
                if (n instanceof AbstractNode an) {
                    an.setAnnotation("skipDebug", true);
                }
            }
            // A use/no declaration's implicit BEGIN evaluates compiler
            // arguments only. Unlike a user-written BEGIN, its invocation is
            // not a debugger-visible source operation.
            if (block instanceof AbstractNode blockNode
                    && blockNode.getBooleanAnnotation("skipSpecialBlockInvokeDebug")) {
                Node invoke = nodes.getLast();
                if (invoke instanceof AbstractNode invokeNode) {
                    invokeNode.setAnnotation("skipDebug", true);
                }
            }
            // Push a CallerStack entry so that caller() inside BEGIN blocks sees the correct
            // package when using the interpreter backend. Without this, the wrapper's interpreter
            // frame inherits the stale "main" CallerStack entry from PerlLanguageProvider.executePerlCode.
            ErrorMessageUtil.SourceLocation loc = parser.ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
            CallerStack.push(
                    parser.ctx.symbolTable.getCurrentPackage(),
                    callerLocation != null ? callerLocation.fileName() : loc.fileName(),
                    callerLocation != null ? callerLocation.lineNumber() : loc.lineNumber());
            try {
                // Deferred phasers must return the anonymous CODE value to the
                // parser so it can be queued.  Compiling that wrapper in VOID
                // context let the interpreter discard the last expression;
                // the JVM happened to preserve it.  BEGIN keeps its caller's
                // requested context because it executes immediately.
                int executionContext = blockPhase.equals("BEGIN")
                        ? contextType : RuntimeContextType.SCALAR;
                int beginPackageLocalLevel = DynamicVariableManager.getLocalLevel();
                String beginSavedPackage = null;
                if (blockPhase.equals("BEGIN")) {
                    // Package declarations are lexical to their enclosing source
                    // block. BEGIN executes immediately through a separate compiled
                    // wrapper, so bracket its runtime package changes explicitly.
                    beginSavedPackage = InterpreterState.currentPackage.get().toString();
                    DynamicVariableManager.pushLocalVariable(InterpreterState.currentPackage.get());
                }
                try {
                    ParserExtensionRegistry.pushActiveParser(parser);
                    try {
                        if (blockPhase.equals("BEGIN")) {
                            enterBeginBlock(parser, block, callerLocation, tokenIndex);
                        }
                        try {
                            result = PerlLanguageProvider.executePerlAST(
                                    new BlockNode(nodes, tokenIndex),
                                    parser.tokens,
                                    parsedArgs,
                                    executionContext);
                        } finally {
                            if (blockPhase.equals("BEGIN")) exitBeginBlock();
                        }
                    } finally {
                        ParserExtensionRegistry.popActiveParser(parser);
                    }
                } finally {
                    if (blockPhase.equals("BEGIN")) {
                        DynamicVariableManager.popToLocalLevel(beginPackageLocalLevel);
                        // BEGIN's temporary wrapper can reset the dynamic stack as
                        // part of its own frame teardown. Restore the package value
                        // explicitly as well so its wrapper cannot escape the source
                        // block's lexical package scope.
                        InterpreterState.currentPackage.get().set(beginSavedPackage);
                    }
                }
            } finally {
                CallerStack.pop();
                Deque<ScopedSymbolTable> scopes = compileTimeMutationScopes.get();
                if (!scopes.isEmpty()) {
                    scopes.pop();
                }
                if (scopes.isEmpty()) {
                    compileTimeMutationScopes.remove();
                }
            }
        } catch (PerlExitException e) {
            // exit() inside BEGIN block should terminate the program, not cause compilation error
            // Re-throw so it propagates to the CLI (Main.main()) which will call System.exit()
            throw e;
        } catch (Throwable t) {
            // JVM invocation wrappers can wrap exit() thrown by a dynamically
            // compiled BEGIN block. Preserve process termination through the
            // parser boundary just as we do for an unwrapped PerlExitException.
            Throwable exitCause = t;
            while (exitCause != null) {
                if (exitCause instanceof PerlExitException exit) {
                    throw exit;
                }
                Throwable next = exitCause.getCause();
                if (next == exitCause) break;
                exitCause = next;
            }

            if (parsedArgs.debugEnabled) {
                // Print full JVM stack
                t.printStackTrace();
                System.out.println();
            }

            String message = null;
            Throwable current = t;
            while (current != null) {
                if (current instanceof PerlDieException die && die.getPayload() != null) {
                    RuntimeScalar payload = die.getPayload().getFirst();
                    if (payload != null && RuntimeScalarType.isReference(payload)) {
                        message = payload.toString();
                    }
                    break;
                }
                Throwable cause = current.getCause();
                if (cause == null || cause == current) {
                    break;
                }
                current = cause;
            }
            if (message == null) {
                message = t.getMessage();
            }
            if (message == null) {
                message = t.getClass().getSimpleName() + " during " + blockPhase;
            }
            if ("BEGIN".equals(blockPhase) && parser.currentClassName != null
                    && message.contains("Can't locate object method \"new\" via package \""
                    + parser.currentClassName + "\"")) {
                ErrorMessageUtil.SourceLocation loc =
                        parser.ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
                String location = " at " + loc.fileName() + " line " + loc.lineNumber() + ".\n";
                throw new PerlCompilerException(
                        "Cannot create an object of incomplete class \"" + parser.currentClassName
                                + "\"" + location
                                + "BEGIN failed--compilation aborted" + location);
            }
            if (!message.endsWith("\n")) {
                message += "\n";
            }
            // The phaser failed while executing the block introduced at
            // tokenIndex.  Reporting the parser's current token points at
            // the following statement (and adds an irrelevant `near` clause)
            // rather than the BEGIN declaration itself.
            int failureTokenIndex = block.getIndex();
            // A BEGIN that installed a __WARN__ handler is reported at the
            // closing brace when that handler (or a subsequent die) aborts
            // compilation.  Ordinary BEGIN failures point at the declaration.
            RuntimeScalar warningHandler = GlobalVariable.getGlobalHash("main::SIG").get("__WARN__");
            if (blockPhase.equals("BEGIN") && warningHandler != null
                    && warningHandler.getDefinedBoolean()) {
                for (int i = Math.min(tokenIndex - 1, parser.tokens.size() - 1);
                        i >= block.getIndex(); i--) {
                    if ("}".equals(parser.tokens.get(i).text)) {
                        failureTokenIndex = i;
                        break;
                    }
                }
            }
            ErrorMessageUtil.SourceLocation loc =
                    parser.ctx.errorUtil.getSourceLocationAccurate(failureTokenIndex);
            String failureFileName = callerLocation != null ? callerLocation.fileName() : loc.fileName();
            int failureLineNumber = callerLocation != null ? callerLocation.lineNumber() : loc.lineNumber();
            // A malformed assignment is a parser/compiler error that Perl
            // labels "BEGIN not safe after errors". Runtime failures that
            // happen while compiling a constant expression (for example
            // division by zero) still use the ordinary BEGIN-failed wording.
            boolean compileErrorInPhaser = message.startsWith("Can't modify ");
            String abortPrefix = blockPhase.equals("BEGIN") && compileErrorInPhaser
                    ? "BEGIN not safe after errors--compilation aborted at "
                    : blockPhase + " failed--compilation aborted at ";
            message += abortPrefix
                    + failureFileName + " line " + failureLineNumber + ".";
            throw new PerlCompilerException(message);
        } finally {
            if (preserveCallerPragmas) {
                restoreStack(parser.ctx.symbolTable.warningFlagsStack, savedWarningFlagsStack);
                restoreStack(parser.ctx.symbolTable.warningFatalStack, savedWarningFatalStack);
                restoreStack(parser.ctx.symbolTable.warningDisabledStack, savedWarningDisabledStack);
                restoreStack(parser.ctx.symbolTable.featureFlagsStack, savedFeatureFlagsStack);
                restoreStack(parser.ctx.symbolTable.strictOptionsStack, savedStrictOptionsStack);
            }
        }
        if (blockPhase.equals("BEGIN")) {
            parser.applyPendingSourceFilter();
        }
        GlobalVariable.setGlobalVariable("main::@", ""); // Reset error variable

        if (!blockPhase.equals("BEGIN")) {
            RuntimeScalar codeRef = result.getFirst();
            switch (blockPhase) {
                case "END" -> saveEndBlock(codeRef);
                case "INIT" -> {
                    // INIT blocks compiled by eval STRING after startup are
                    // too late for the program-start queue.
                    if (!(parser.parsingEvalString
                            && "RUN".equals(GlobalVariable.getGlobalVariable(GLOBAL_PHASE).toString()))) {
                        saveInitBlock(codeRef);
                    }
                }
                case "CHECK" -> saveCheckBlock(codeRef);
                case "UNITCHECK" -> {
                    // Some embedding eval paths historically supplied no
                    // queue.  Each parser still owns a real UNITCHECK queue;
                    // initialize it here rather than losing a phaser to a
                    // null runtime array.
                    if (parser.ctx.unitcheckBlocks == null) {
                        parser.ctx.unitcheckBlocks = new RuntimeArray();
                    }
                    RuntimeArray.push(parser.ctx.unitcheckBlocks, codeRef);
                }
            }
        }

        return result;
    }

    /**
     * BEGIN executes only after its complete body has been parsed.  A #line
     * directive in that body therefore supplies the COP seen by caller(), even
     * when the wrapper invocation is emitted at the closing brace.  Return the
     * first token on the last such directive's following line, whose source
     * mapping carries the requested logical location.
     */
    private static LineDirectiveLocation lineDirectiveLocation(Parser parser, int start, int end) {
        LineDirectiveLocation result = null;
        for (int i = Math.max(0, start); i < Math.min(end, parser.tokens.size()); i++) {
            var token = parser.tokens.get(i);
            if (!token.text.equals("#")) {
                continue;
            }
            int cursor = i + 1;
            while (cursor < end && parser.tokens.get(cursor).type == LexerTokenType.WHITESPACE) cursor++;
            if (cursor >= end || !parser.tokens.get(cursor).text.equals("line")) continue;
            cursor++;
            while (cursor < end && parser.tokens.get(cursor).type == LexerTokenType.WHITESPACE) cursor++;
            if (cursor >= end) continue;
            int lineNumber;
            try {
                lineNumber = Integer.parseInt(parser.tokens.get(cursor).text);
            } catch (NumberFormatException ignored) {
                continue;
            }
            while (cursor < end && parser.tokens.get(cursor).type != LexerTokenType.NEWLINE) cursor++;
            if (cursor + 1 < end) {
                int locationToken = cursor + 1;
                var location = parser.ctx.errorUtil.getSourceLocationAccurate(locationToken);
                result = new LineDirectiveLocation(location.fileName(), lineNumber, locationToken);
            }
        }
        return result;
    }

    private record LineDirectiveLocation(String fileName, int lineNumber, int tokenIndex) {
    }

    private record ActiveBeginSource(String fileName, int firstLine, int lastLine) {
    }
}
