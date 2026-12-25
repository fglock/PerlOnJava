package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.frontend.astnode.AbstractNode;
import org.perlonjava.frontend.astnode.FormatNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.astnode.IdentifierNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.PerlParserException;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.CompilationRuntimeState;
import org.perlonjava.runtime.perlmodule.Strict;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.perlonjava.frontend.parser.SpecialBlockParser.setCurrentScope;
import static org.perlonjava.frontend.parser.TokenUtils.peek;

/**
 * The Parser class is responsible for parsing a list of tokens into an abstract syntax tree (AST).
 * It handles operator precedence, associativity, and special token combinations.
 */
public class Parser {

    /**
     * A lexical-sub forward declaration can discover an unavailable closure
     * only while parsing a nested body, but Perl emits that warning when the
     * declaration's owning anonymous CV is created.  Keep that ownership as
     * parser structure rather than recovering it from generated variable
     * names or source position.
     */
    public static final class LexicalSubWarningFrame {
        public final boolean anonymous;
        public String warning;
        public String location;

        LexicalSubWarningFrame(boolean anonymous) {
            this.anonymous = anonymous;
        }
    }

    // Round 23: lazy-initialized — only created when a subroutine or anonymous
    // closure is actually parsed.  A plain `eval "$x += $y"` never needs them.
    public Deque<LexicalSubWarningFrame> lexicalSubWarningFrames;

    // Perl's constant-CV optimization is sensitive to the order in which
    // closures capture a lexical.  Keep the captures made by earlier
    // anonymous closures in each lexical scope so a later `sub () { $x }`
    // can decline the optimization when $x has already escaped.
    // Round 23: lazy-initialized — allocate only when an anonymous sub is parsed.
    private Map<LexicalSubWarningFrame, Set<String>> anonymousClosureCaptures;
    private Map<LexicalSubWarningFrame, Map<String, List<Node>>> lexicalConstantCandidates;
    private Map<SymbolTable.SymbolEntry, List<Node>> phaserLexicalConstantCandidates;
    private Set<SymbolTable.SymbolEntry> deferredPhaserCaptures;
    private Map<LexicalSubWarningFrame, Set<String>> refaliasLexicals;
    private Map<String, Integer> priorLexicalMutations;

    /** Lazy accessor for the subroutine-warning frame stack (only needed inside sub bodies). */
    public Deque<LexicalSubWarningFrame> lexicalSubWarningFrames() {
        if (lexicalSubWarningFrames == null) lexicalSubWarningFrames = new ArrayDeque<>();
        return lexicalSubWarningFrames;
    }

    /** The anonymous CV currently enclosing the subroutine being parsed. */
    public LexicalSubWarningFrame enclosingAnonymousClosureFrame() {
        if (lexicalSubWarningFrames == null) return null;
        var frames = lexicalSubWarningFrames.iterator();
        if (frames.hasNext()) frames.next(); // current subroutine
        return frames.hasNext() ? frames.next() : null;
    }

    public boolean hasPriorAnonymousClosureCapture(LexicalSubWarningFrame owner,
                                                    Set<String> names) {
        if (owner == null || anonymousClosureCaptures == null) return false;
        Set<String> prior = anonymousClosureCaptures.get(owner);
        if (prior == null || prior.isEmpty()) return false;
        for (String name : names) {
            if (prior.contains(name)) return true;
        }
        return false;
    }

    public void noteAnonymousClosureCaptures(LexicalSubWarningFrame owner,
                                              Set<String> names) {
        if (owner == null || names.isEmpty()) return;
        if (anonymousClosureCaptures == null) anonymousClosureCaptures = new IdentityHashMap<>();
        anonymousClosureCaptures.computeIfAbsent(owner, ignored -> new HashSet<>()).addAll(names);
    }

    public void noteLexicalConstantCandidate(LexicalSubWarningFrame owner, String name, Node node) {
        if (owner == null || name == null || node == null) return;
        if (lexicalConstantCandidates == null) lexicalConstantCandidates = new IdentityHashMap<>();
        lexicalConstantCandidates.computeIfAbsent(owner, ignored -> new LinkedHashMap<>())
                .computeIfAbsent(name, ignored -> new ArrayList<>()).add(node);
    }

    boolean hasDeferredPhaserCapture(SymbolTable.SymbolEntry lexical) {
        return deferredPhaserCaptures != null && deferredPhaserCaptures.contains(lexical);
    }

    void notePhaserLexicalConstantCandidate(SymbolTable.SymbolEntry lexical, Node candidate) {
        if (lexical == null) return;
        if (phaserLexicalConstantCandidates == null) {
            phaserLexicalConstantCandidates = new IdentityHashMap<>();
        }
        phaserLexicalConstantCandidates.computeIfAbsent(lexical, ignored -> new ArrayList<>())
                .add(candidate);
    }

    void noteDeferredPhaserCapture(SymbolTable.SymbolEntry lexical) {
        // A deferred phaser keeps the same pad cell alive. Key candidates by
        // declaration so that a phaser capturing a shadowed name has no effect.
        if (deferredPhaserCaptures == null) {
            deferredPhaserCaptures = Collections.newSetFromMap(new IdentityHashMap<>());
        }
        if (deferredPhaserCaptures.add(lexical) && phaserLexicalConstantCandidates != null) {
            List<Node> candidates = phaserLexicalConstantCandidates.remove(lexical);
            if (candidates != null) {
                for (Node candidate : candidates) {
                    candidate.setAnnotation("simpleLexicalConstantCandidate", false);
                    candidate.setAnnotation("deferredConstantCvError", null);
                }
            }
        }
    }

    public void noteRefaliasLexical(String name) {
        if (name == null || lexicalSubWarningFrames == null) return;
        for (LexicalSubWarningFrame frame : lexicalSubWarningFrames) {
            if (frame.anonymous) {
                if (refaliasLexicals == null) refaliasLexicals = new IdentityHashMap<>();
                refaliasLexicals.computeIfAbsent(frame, ignored -> new HashSet<>()).add(name);
                return;
            }
        }
    }

    public boolean hasRefaliasLexical(LexicalSubWarningFrame owner, String name) {
        return owner != null && refaliasLexicals != null
                && refaliasLexicals.getOrDefault(owner, Set.of()).contains(name);
    }

    /** Record a write parsed after a candidate CV in the same anonymous scope. */
    public void noteLexicalConstantMutation(String name, int sourceIndex) {
        if (name == null) return;
        if (priorLexicalMutations == null) priorLexicalMutations = new LinkedHashMap<>();
        priorLexicalMutations.putIfAbsent(name, sourceIndex);
        if (lexicalSubWarningFrames == null) return;
        for (LexicalSubWarningFrame frame : lexicalSubWarningFrames) {
            if (!frame.anonymous) continue;
            List<Node> candidates = lexicalConstantCandidates == null ? null
                    : lexicalConstantCandidates.getOrDefault(frame, Map.of()).get(name);
            if (candidates == null) return;
            for (Node candidate : candidates) {
                if (candidate instanceof AbstractNode annotated
                        && annotated.getBooleanAnnotation("simpleLexicalConstantCandidate")) {
                    if (annotated.getBooleanAnnotation("optimizedLexicalConstantCandidate")) {
                        annotated.setAnnotation("simpleLexicalConstantCandidate", false);
                    } else {
                        annotated.setAnnotation("deferredConstantCvError",
                                "Constants from lexical variables potentially modified elsewhere are no longer permitted");
                    }
                }
            }
            return;
        }
    }

    public boolean hasPriorLexicalMutationBefore(Set<String> names, int sourceIndex) {
        if (priorLexicalMutations == null) return false;
        for (String name : names) {
            Integer mutationIndex = priorLexicalMutations.get(name);
            if (mutationIndex != null && mutationIndex < sourceIndex) return true;
        }
        return false;
    }

    // Format argument text is re-tokenized and may be parsed after the normal
    // symbol-table scope has been unwound.  Retain source-level lexical-sub
    // declarations for the lifetime of each parser block so a format can
    // snapshot what was visible at its declaration site.
    private final Deque<Set<String>> lexicalSubDeclarationFrames = new ArrayDeque<>();

    public void enterLexicalSubDeclarationFrame() {
        lexicalSubDeclarationFrames.push(new HashSet<>());
    }

    public void exitLexicalSubDeclarationFrame() {
        lexicalSubDeclarationFrames.pop();
    }

    public void declareLexicalSubroutine(String name) {
        ctx.lexicalSubroutineDeclarations.add(name);
        if (!lexicalSubDeclarationFrames.isEmpty()) {
            lexicalSubDeclarationFrames.peek().add(name);
        }
    }

    public boolean hasVisibleLexicalSubroutine(String name) {
        if (ctx.lexicalSubroutineDeclarations.contains(name)) {
            return true;
        }
        for (Set<String> frame : lexicalSubDeclarationFrames) {
            if (frame.contains(name)) {
                return true;
            }
        }
        return false;
    }

    // Context for code emission.
    public final EmitterContext ctx;

    // Regex callbacks have their own return semantics. Constants inside their
    // nested statement blocks must not be diagnosed as discarded expressions.
    private int regexCallbackBodyDepth;

    public void enterRegexCallbackBody() {
        regexCallbackBodyDepth++;
    }

    public void leaveRegexCallbackBody() {
        if (regexCallbackBodyDepth <= 0) {
            throw new IllegalStateException("Regex callback parser context is unbalanced");
        }
        regexCallbackBodyDepth--;
    }

    public boolean isParsingRegexCallbackBody() {
        return regexCallbackBodyDepth > 0;
    }
    // List of tokens to be parsed.
    public final List<LexerToken> tokens;
    // List to store format nodes encountered during parsing.
    private final List<FormatNode> formatNodes = new ArrayList<>();
    private final List<int[]> formatBodyTokenRanges = new ArrayList<>();
    private boolean sourceFilterPending;
    // List to store completed format nodes after template parsing.
    private final List<FormatNode> completedFormatNodes = new ArrayList<>();
    private final List<String> deferredDiagnostics = new ArrayList<>();
    // A special-block prototype warning is emitted immediately, but Perl also
    // retains it when a later terminal parser error aborts the same unit.
    // Keep the already-formatted text separately from recoverable errors: a
    // successful unit must remain a warning rather than a compile failure.
    private final List<String> specialBlockPrototypeWarnings = new ArrayList<>();
    // Current index in the token list.
    public int tokenIndex = 0;
    /** Index of the parsed source-level __DATA__/__END__ boundary, or -1. */
    int dataSectionTokenIndex = -1;
    /** Nesting depth of expression parsing, used by parser plugins to reject statements in expressions. */
    public int expressionParseDepth = 0;
    // Flags to indicate special parsing states.
    public boolean parsingForLoopVariable = false;
    // Nesting depth of runtime loop bodies currently being parsed.  A lexical
    // sub declared here must be instantiated when the loop body runs so its
    // closure captures the iteration's localized lexical cell.
    public int parsingRuntimeLoopBodyDepth = 0;
    // Nesting depth of given blocks currently being parsed. `when` and
    // `default` are only valid within a topicalizer.
    public int parsingGivenDepth = 0;
    // A foreach that topicalizes $_ accepts when/default, but an eval nested
    // directly in it needs Perl's distinct loop-topicalizer diagnostics.
    public int parsingLoopTopicalizerDepth = 0;
    // Each eval BLOCK remembers the surrounding given depth.  A break or
    // continue at that depth belongs to the eval boundary, not to a caller's
    // topicalizer; a deeper given declared inside the eval remains valid.
    public final java.util.ArrayDeque<Integer> evalGivenDepthBaselines = new java.util.ArrayDeque<>();
    public boolean parsingTakeReference = false;
    /** Keep a heredoc header newline as an expression boundary after `\\&name`. */
    public boolean deferHeredocAfterCodeReference = false;
    /** Stop a named-unary prototype argument before an adjacent slash pattern. */
    public boolean parsingNamedUnaryPrototypeArgument = false;
    // Format argument lines are parsed by a short-lived child parser.  Record
    // the lexical sub it resolved so the detached RuntimeFormat can retain
    // that semantic fact after the surrounding lexical pad has gone away.
    public boolean parsingFormatArgumentLine = false;
    public String formatArgumentLexicalSubName;
    public boolean parsingDynamicGlobAssignmentRhs = false;
    // The CORE operator whose prototype arguments are currently being parsed.
    // This lets an incomplete sigil such as the trailing `$` in `flock _$`
    // report the operator's arity error instead of a generic variable error.
    public String parsingPrototypeOperator = null;
    // Are we parsing the class variable in indirect object syntax? (e.g. import $pkg ())
    public boolean parsingIndirectObject = false;
    // Are we currently parsing a my/our/state declaration's variable list?
    // Used to suppress strict vars checking for the variable being declared.
    public boolean parsingDeclaration = false;
    // True only while parsing the body of an async subroutine. Nested ordinary
    // subs reset this flag so await placement checks remain lexical.
    public boolean parsingFutureAsyncAwaitSub = false;
    // Non-null while parsing a syntax region in which Future::AsyncAwait
    // cannot safely suspend and later reconstruct Perl's implicit aliases.
    public String futureAsyncAwaitForbiddenContext;
    // Set on parsers created for eval STRING. Nested async declarations still
    // set parsingFutureAsyncAwaitSub and may contain await normally.
    public boolean parsingEvalString = false;
    // Flags set during parsing to let BytecodeCompiler skip unused analysis passes.
    // Each is set at the creation site of the corresponding AST node type.
    public boolean parsedGoto = false;
    public boolean parsedLabels = false;
    public boolean parsedDefer = false;
    public boolean parsedGiven = false;
    public boolean parsedEvalOrRegex = false;
    // Set when local, delete_local, lock, or a no-warnings scope is parsed.
    // Lets BytecodeCompiler skip FindDeclarationVisitor.containsLocalOrDefer traversals
    // for eval strings that contain none of these constructs.
    public boolean parsedLocal = false;
    // Set when a named subroutine definition is parsed inside an eval STRING.
    // Used to trigger outer-variable aliasing after parsing (subs need aliases
    // before they are called, not before the parse phase itself).
    public boolean parsedNamedSub = false;
    // Warning scope captured for the subroutine currently being parsed.
    public boolean signatureArgsWarningsEnabled = true;
    // True while parsing a body nested inside a subroutine that has a Perl
    // signature.  Nested named subs need the conservative closure capture
    // path for signature lexicals; ordinary named subs must retain selective
    // capture to avoid retaining the entire surrounding lexical environment.
    public boolean parsingSignaturedSubroutine = false;
    /** True while a parser extension delegates a function declaration to core signatures. */
    public boolean parsingFunctionParametersDeclaration = false;
    /** True while parsing an explicit-invocant Function::Parameters method. */
    public boolean parsingFunctionParametersMethod = false;
    /** True for configurations where a colon may optionally mark invocants. */
    public boolean parsingFunctionParametersOptionalInvocant = false;
    /** Number of leading positional parameters used as Function::Parameters invocants. */
    public int functionParametersInvocantCount = 1;
    /** Configured type objects for implicit Function::Parameters invocants. */
    public Map<String, RuntimeScalar> functionParametersInvocantTypeObjects = Map.of();
    /** Whether configured Function::Parameters signatures enforce exact arity. */
    public boolean functionParametersStrict = true;
    /** Whether configured Function::Parameters signatures run type constraints. */
    public boolean functionParametersCheckArgumentTypes = true;
    public boolean functionParametersTypes = true;
    /** Active Function::Parameters keyword, retained for signature metadata. */
    public String functionParametersKeyword;
    /** Default attributes supplied by the active Function::Parameters keyword. */
    public List<String> functionParametersAttributes = List.of();
    /** Install a named Function::Parameters declaration when its statement runs. */
    public boolean functionParametersRuntime;
    /** Whether Function::Parameters signatures accept default arguments. */
    public boolean functionParametersDefaultArguments = true;
    public String functionParametersInstallSub;
    /** Runtime code reference used to install configured Function::Parameters subs. */
    public RuntimeScalar functionParametersInstallSubCallback;
    private RuntimeScalar warnedMalformedFunctionParametersConfig;
    public String functionParametersTypeReifier;
    /** Optional compile-time callback used by Function::Parameters reify_type. */
    public org.perlonjava.runtime.runtimetypes.RuntimeScalar functionParametersTypeReifierCallback;
    // Are we parsing the top level script?
    public boolean isTopLevelScript = false;
    // Are we parsing inside a class block?
    public boolean isInClassBlock = false;
    /** Name of the class whose body is currently being parsed, if any. */
    public String currentClassName = null;
    // Are we parsing inside a method?
    public boolean isInMethod = false;
    /** True while parsing a class field initializer expression. */
    public boolean isInFieldInitializer = false;
    // Are we parsing inside a braced dereference like %{...} or @{...}?
    // When true, inner {} should default to hash constructor, not block.
    public boolean insideBracedDereference = false;
    // map/grep/sort blocks start in term context. An ambiguous leading inner
    // brace is therefore an anonymous hashref, not a nested block.
    public boolean insideBlockOperatorArgument = false;
    // List to store ADJUST blocks for the current class
    public List<Node> classAdjustBlocks = new ArrayList<>();

    // Object::Pad BUILD blocks run after generated field initialization.
    public List<Node> classBuildBlocks = new ArrayList<>();
    // Legacy Object::Pad ADJUSTPARAMS blocks mutate constructor parameters
    // before strict parameter validation and field initialization.
    public List<Node> classAdjustParamsBlocks = new ArrayList<>();
    // Fields declared after a unit-class declaration (`class Name;`).  Unlike
    // a braced class, those declarations arrive as subsequent statements.
    public final Map<String, List<OperatorNode>> unitClassFields = new LinkedHashMap<>();
    /** ADJUST blocks following unit-class declarations, keyed by class name. */
    public final Map<String, List<Node>> unitClassAdjustBlocks = new LinkedHashMap<>();
    /** Prototypes published by declaration headers while this source is parsed. */
    public final Map<String, String> declaredSubPrototypes = new LinkedHashMap<>();
    /** Function::Parameters prototype declarations apply inside their own recursive body. */
    public final Set<String> functionParametersDeclaredPrototypes = new LinkedHashSet<>();
    /** Named subroutines whose bodies are currently being parsed, including closure ancestors. */
    public final Deque<String> compilingSubroutineBodies = new ArrayDeque<>();
    // List to store heredoc nodes encountered during parsing.
    private List<OperatorNode> heredocNodes = new ArrayList<>();
    // When heredocs are processed before BEGIN blocks, this tracks where to skip to
    // after the NEWLINE (past the heredoc content that was already consumed).
    public int heredocSkipToIndex = -1;
    // The specific NEWLINE token index that should trigger the skip.
    public int heredocNewlineIndex = -1;
    /** Keep pending heredoc bodies out of lookahead while parsing a postfix condition. */
    public boolean deferHeredocProcessing = false;
    // Base line number for string sub-parsers. When > 0, this parser operates on
    // re-tokenized string content and __LINE__ should use this as the base line,
    // counting newlines from the inner token list to offset from it.
    public int baseLineNumber = 0;
    // Logical file paired with baseLineNumber for re-tokenized quoted strings.
    // Nested interpolation has token indices local to the string, so runtime
    // caller() metadata must carry this coordinate explicitly.
    public String baseSourceFileName = null;
    // Source-line offsets are indexed once by token identity. String parsing used
    // to rescan every preceding token for every quote-like operator, which made
    // large generated Perl data files (notably CPAN CHECKSUMS) quadratic to parse.
    // Identity keys remain valid when parsing rewrites or removes nearby tokens.
    private int[] sourceLineOffsets;
    private int sourceLineOffsetsTokenCount;
    /**
     * When {@code true} (qq and normal strings), {@link Variable#parseBracedVariable} may rewrite
     * {@code \"} before {@code "} inside {@code ${...}} so patterns like {@code "${\"name\"}"}
     * interpolate {@code $name}. When {@code false} (qx / command heredocs), keep the backslash so
     * {@code ${\"hello"}} parses as a reference to the string {@code hello} and dereferences it,
     * matching Perl 5.
     */
    public boolean preprocessBracedBackslashQuotesInInterpolation = true;

    /**
     * Constructs a Parser with the given context and tokens.
     *
     * @param ctx    The context for code emission.
     * @param tokens The list of tokens to parse.
     */
    public Parser(EmitterContext ctx, List<LexerToken> tokens) {
        this.ctx = ctx;
        this.tokens = tokens;
        if (ctx != null && ctx.symbolTable != null) {
            setCurrentScope(ctx.symbolTable);
        }
    }

    /** Suppress repeat warnings for the same malformed lexical config value. */
    public boolean markMalformedFunctionParametersConfigWarning(RuntimeScalar value) {
        if (value == null || org.perlonjava.runtime.runtimetypes.RuntimeScalarType.isReference(value)) {
            warnedMalformedFunctionParametersConfig = null;
            return false;
        }
        if (value == warnedMalformedFunctionParametersConfig) return false;
        warnedMalformedFunctionParametersConfig = value;
        return true;
    }

    // Add this constructor to the Parser class
    public Parser(EmitterContext ctx, List<LexerToken> tokens, List<OperatorNode> sharedHeredocNodes) {
        this.ctx = ctx;
        this.tokens = tokens;
        this.tokenIndex = 0;
        // Share the heredoc nodes list instead of creating a new one
        this.heredocNodes = sharedHeredocNodes;
        if (ctx != null && ctx.symbolTable != null) {
            setCurrentScope(ctx.symbolTable);
        }
    }

    public void registerKeywordPlugin(String keyword, ParserKeywordPlugin plugin) {
        ctx.symbolTable.registerParserKeywordPlugin(keyword, plugin);
    }

    public void removeKeywordPlugin(String keyword) {
        ctx.symbolTable.removeParserKeywordPlugin(keyword);
    }

    public ParserKeywordPlugin getKeywordPlugin(String keyword) {
        return ctx.symbolTable.getParserKeywordPlugin(keyword);
    }

    public java.util.Map<String, ParserKeywordPlugin> getVisibleParserKeywordPlugins() {
        return ctx.symbolTable.getVisibleParserKeywordPlugins();
    }

    private void indexSourceLines() {
        int size = tokens.size();
        sourceLineOffsetsTokenCount = size;
        sourceLineOffsets = new int[size];
        int lineOffset = 0;
        for (int i = 0; i < size; i++) {
            sourceLineOffsets[i] = lineOffset;
            if (tokens.get(i).type == LexerTokenType.NEWLINE) {
                lineOffset++;
            }
        }
    }

    /** Return the source line at a token without repeatedly scanning the token list. */
    public int sourceLineAt(int tokenIndex) {
        int baseLine = baseLineNumber > 0 ? baseLineNumber : 1;
        if (sourceLineOffsets == null) {
            indexSourceLines();
        }
        if (tokenIndex >= 0 && tokenIndex < sourceLineOffsetsTokenCount
                && tokens.size() == sourceLineOffsetsTokenCount) {
            return baseLine + sourceLineOffsets[tokenIndex];
        }

        // Synthetic tokens are rare; retain a correctness fallback for them.
        int sourceLine = baseLine;
        for (int i = 0; i < Math.min(tokenIndex, tokens.size()); i++) {
            if (tokens.get(i).type == LexerTokenType.NEWLINE) {
                sourceLine++;
            }
        }
        return sourceLine;
    }

    public static boolean isExpressionTerminator(LexerToken token) {
        return token.type == LexerTokenType.EOF || ParserTables.TERMINATORS.contains(token.text);
    }

    /**
     * Returns the list of heredoc nodes encountered during parsing.
     *
     * @return The list of heredoc nodes.
     */
    public List<OperatorNode> getHeredocNodes() {
        return heredocNodes;
    }

    /**
     * Returns the list of format nodes encountered during parsing.
     *
     * @return The list of format nodes.
     */
    public List<FormatNode> getFormatNodes() {
        return formatNodes;
    }

    /**
     * Returns the list of completed format nodes after template parsing.
     *
     * @return The list of completed format nodes.
     */
    public List<FormatNode> getCompletedFormatNodes() {
        return completedFormatNodes;
    }

    /**
     * Retrieves the precedence of the given operator.
     *
     * @param operator The operator to check.
     * @return The precedence level of the operator.
     */
    public int getPrecedence(String operator) {
        return ParserTables.precedenceMap.getOrDefault(operator, 24);
    }

    /**
     * Parses the tokens into an abstract syntax tree (AST).
     *
     * @return The root node of the parsed AST.
     */
    public Node parse() {
        if (tokens.get(tokenIndex).text.equals("=")) {
            // looks like pod: insert a newline to trigger pod parsing
            tokens.addFirst(new LexerToken(LexerTokenType.NEWLINE, "\n"));
        }
        // XS APIs such as Devel::Hook expose the special-block queue of the
        // compilation currently in progress. Nested require/eval parsers each
        // get their own queue, so keep the ownership explicit and stack based.
        RuntimeArray parserUnitcheckQueue = ctx.unitcheckBlocks != null
                ? ctx.unitcheckBlocks : new RuntimeArray();
        CompilationRuntimeState compilationState = PerlRuntime.current().compilationState;
        compilationState.unitcheckQueueStack.get().push(parserUnitcheckQueue);
        Node ast;
        try {
            ast = ParseBlock.parseBlock(this);
        } catch (PerlCompilerException | PerlParserException exception) {
            String conflictMarkers = conflictMarkerDiagnostics();
            if (!conflictMarkers.isEmpty()) {
                throw new PerlParserException(conflictMarkers);
            }
            // Recoverable diagnostics (such as strict vars) are normally
            // reported after parsing.  If a later syntax error aborts parsing,
            // retain those earlier diagnostics ahead of the terminal error,
            // matching Perl's multi-error compile output.
            if (!deferredDiagnostics.isEmpty() || !specialBlockPrototypeWarnings.isEmpty()) {
                String terminalDiagnostic = exception.getMessage();
                // A prototype-bearing special block followed by incomplete
                // source reaches EOF after the warning.  Perl reports the
                // EOF form rather than the generic empty-context form.
                if (!specialBlockPrototypeWarnings.isEmpty()
                        && TokenUtils.peek(this).type == LexerTokenType.EOF
                        && terminalDiagnostic != null
                        && terminalDiagnostic.startsWith("syntax error at ")
                        && (terminalDiagnostic.contains(", near \"\"")
                            || terminalDiagnostic.contains(", at EOF\n"))) {
                    ErrorMessageUtil.SourceLocation location =
                            ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
                    if (terminalDiagnostic.contains(", near \"\"")) {
                        terminalDiagnostic = "syntax error at " + location.fileName()
                                + " line " + location.lineNumber() + ", at EOF\n";
                    }
                    if (!terminalDiagnostic.contains("aborted due to compilation errors.")) {
                        terminalDiagnostic += "Execution of " + location.fileName()
                                + " aborted due to compilation errors.\n";
                    }
                }
                throw new PerlCompilerException(
                        String.join("", deferredDiagnostics) + terminalDiagnostic);
            }
            throw exception;
        } finally {
            compilationState.unitcheckQueueStack.get().pop();
        }
        String conflictMarkers = conflictMarkerDiagnostics();
        if (!conflictMarkers.isEmpty()) {
            throw new PerlParserException(conflictMarkers);
        }
        // ParseBlock stops before a closing brace so callers parsing a nested
        // block can consume it. At file/eval scope there is no such caller:
        // leaving it accepted makes `eval 'sub {} }'` silently compile.
        LexerToken remaining = TokenUtils.peek(this);
        if (remaining.type == LexerTokenType.OPERATOR && "}".equals(remaining.text)) {
            ErrorMessageUtil.SourceLocation loc = ctx.errorUtil
                    .getSourceLocationAccurate(tokenIndex);
            String message = "Unmatched right curly bracket at " + loc.fileName()
                    + " line " + loc.lineNumber() + ", at end of line\n"
                    + ctx.errorUtil.errorMessage(tokenIndex, "syntax error")
                    + "Execution of " + loc.fileName()
                    + " aborted due to compilation errors.\n";
            throw new PerlCompilerException(message);
        }
        // Mark the AST as a top-level file block for proper bare block return value handling
        // This annotation is checked in EmitBlock to handle RUNTIME context bare blocks
        if (!isTopLevelScript && ast instanceof AbstractNode) {
            // For do "file" and require, mark the block so bare blocks return their value
            ((AbstractNode) ast).setAnnotation("isFileLevelBlock", true);
        }
        if (!getHeredocNodes().isEmpty()) {
            ParseHeredoc.heredocError(this);
        }
        if (!deferredDiagnostics.isEmpty()) {
            throw new PerlCompilerException(String.join("", deferredDiagnostics));
        }
        return ast;
    }

    /** Report marker tokens that parser string readers did not consume as literal data. */
    private String conflictMarkerDiagnostics() {
        StringBuilder diagnostics = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            if (dataSectionTokenIndex >= 0 && i >= dataSectionTokenIndex) {
                break;
            }
            boolean inFormatBody = false;
            for (int[] range : formatBodyTokenRanges) {
                if (i >= range[0] && i < range[1]) {
                    inFormatBody = true;
                    break;
                }
            }
            if (inFormatBody) {
                continue;
            }
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.CONFLICT_MARKER) {
                ErrorMessageUtil.SourceLocation location =
                        ctx.errorUtil.getSourceLocationAccurate(i);
                diagnostics.append("Version control conflict marker at ")
                        .append(location.fileName()).append(" line ")
                        .append(location.lineNumber()).append(", near \"")
                        .append(token.text.substring(0, 7)).append("\"\n");
            }
        }
        return diagnostics.toString();
    }

    /** Exclude literal format-picture tokens from source-level diagnostics. */
    public void recordFormatBodyTokenRange(int start, int end) {
        formatBodyTokenRanges.add(new int[] {start, end});
    }

    /** Defer a filter installed by a synthetic eval until its enclosing BEGIN returns. */
    public void deferSourceFilter() {
        sourceFilterPending = true;
    }

    /** Apply a deferred filter after the synthetic BEGIN execution has unwound. */
    public void applyPendingSourceFilter() {
        if (sourceFilterPending) {
            sourceFilterPending = false;
            StatementParser.applySourceFilterToRemainingTokens(this);
        }
    }

    /** Record a parse-time diagnostic after consuming a recoverable statement. */
    public void deferErrorAtToken(int index, String message) {
        deferredDiagnostics.add(ctx.errorUtil.errorMessage(index, message));
    }

    /** Record an already formatted recoverable diagnostic. */
    public void deferDiagnostic(String diagnostic) {
        deferredDiagnostics.add(diagnostic);
        // Perl stops after the tenth compile diagnostic, leaving this marker
        // after the final reported error.  Deferred recovery errors must count
        // toward that limit just like immediately-thrown parser errors.
        if (deferredDiagnostics.size() == 10) {
            String fileName = ctx.errorUtil.getSourceLocationAccurate(Math.max(0, tokenIndex - 1)).fileName();
            deferredDiagnostics.add(fileName + " has too many errors.\n");
        }
    }

    /** Retain an emitted special-block prototype warning for a later fatal parse error. */
    public void recordSpecialBlockPrototypeWarning(String diagnostic) {
        specialBlockPrototypeWarnings.add(diagnostic);
    }

    /** Number of recoverable compile diagnostics accumulated so far. */
    public int deferredDiagnosticCount() {
        return deferredDiagnostics.size();
    }

    /** Record a diagnostic whose source excerpt must end at a trailing comma. */
    public void deferErrorAtTokenWithoutTrailingCommaWhitespace(int index, String message) {
        String diagnostic = ctx.errorUtil.errorMessage(index, message);
        deferredDiagnostics.add(diagnostic.replace(", \"\n", ",\"\n"));
    }

    /**
     * Parses an expression based on operator precedence.
     * <p>
     * Higher precedence means tighter: `*` has higher precedence than `+`
     * <p>
     * Explanation of the  <a href="https://en.wikipedia.org/wiki/Operator-precedence_parser">precedence climbing method</a>
     * can be found in Wikipedia.
     * </p>
     *
     * @param precedence The precedence level of the current expression.
     * @return The root node of the parsed expression.
     */
    public Node parseExpression(int precedence) {
        expressionParseDepth++;
        try {
        // First, parse the primary expression (like a number or a variable).
        Node left = ParsePrimary.parsePrimary(this);

        // Continuously process tokens until we reach the end of the expression.
        while (true) {
            // Peek at the next token to determine what to do next.
            LexerToken token = peek(this);

            if (deferHeredocAfterCodeReference && token.type == LexerTokenType.NEWLINE) {
                break;
            }

            if (token.text.equals("/")
                    && StringParser.isUnterminatedAdjacentSlashPattern(this, tokenIndex)) {
                if (parsingNamedUnaryPrototypeArgument) {
                    break;
                }
                if (Boolean.TRUE.equals(left.getAnnotation("prototypeUnarySlashFollows"))) {
                    throw PerlCompilerException.withSourceLocation(
                            tokenIndex, "Search pattern not terminated", ctx.errorUtil);
                }
            }

            // Perl permits infix operators to be explicitly qualified through
            // CORE, for example `$a CORE::eq $b`. Collapse the three-token
            // spelling in infix position so normal precedence handling applies.
            if ("CORE".equals(token.text) && tokenIndex + 2 < tokens.size()
                    && "::".equals(tokens.get(tokenIndex + 1).text)
                    && ParserTables.INFIX_OP.contains(tokens.get(tokenIndex + 2).text)) {
                String collapsedOpText = tokens.get(tokenIndex + 2).text;
                tokens.remove(tokenIndex + 2);
                tokens.remove(tokenIndex + 1);
                token = LexerToken.of(LexerTokenType.OPERATOR, collapsedOpText);
                tokens.set(tokenIndex, token);
            }

            // Check if we have reached the end of the input (EOF) or a terminator (like `;`).
            if (isExpressionTerminator(token)) {
                break; // Exit the loop if we're done parsing.
            }

            PerlParserException adjacentBaseLiteralError =
                    adjacentIncompleteBaseLiteralError(left, token);
            if (adjacentBaseLiteralError != null) {
                throw adjacentBaseLiteralError;
            }

            // Get the precedence of the current token.
            int tokenPrecedence = getPrecedence(token.text);

            // Special case: if this is an IDENTIFIER that's a quote-like operator with high precedence,
            // it's not actually an infix operator - stop parsing here
            if (token.type == LexerTokenType.IDENTIFIER &&
                    tokenPrecedence == 24 &&
                    ParsePrimary.isIsQuoteLikeOperator(token.text)) {
                // This is a quote-like operator that should be parsed as a new expression, not as infix
                break;
            }

            // If the token's precedence is less than or equal to the precedence of the current expression, stop parsing.
            if (tokenPrecedence <= precedence) {
                break;
            }

            // Check for the special case of 'x=' tokens;
            // This handles cases where 'x=' is used as an operator.
            // The token combination is also used in assignments like '$x=3'.
            if (token.text.equals("x") && tokens.get(tokenIndex + 1).text.equals("=")) {
                // Check if this is actually 'x =>' (fat comma autoquoting)
                // In that case, 'x' should be treated as a bareword, not as the repetition operator
                // This is critical for Moo which uses hash keys like: x => 1
                // Without this fix, 'x =>' would be parsed as repetition operator 'x=' followed by '>'
                if (tokens.get(tokenIndex + 2).text.equals(">")) {
                    break; // Stop parsing infix, let 'x' be parsed as a bareword argument
                }
                // Combine 'x' and '=' into a single token 'x='
                // Remove the '=' token from the list as it is now part of 'x='
                tokens.remove(tokenIndex + 1);
                token = LexerToken.of(LexerTokenType.OPERATOR, "x=");
                tokens.set(tokenIndex, token);
            }

            // Check for the special case of 'x3' style tokens
            // This handles cases where 'x' is followed directly by a number without space
            if (token.text.startsWith("x") && token.text.length() > 1) {
                String remainder = token.text.substring(1);
                // Perl permits the repetition operator to touch a numeric
                // literal (`"z"x1e3`). The lexer necessarily reads that as
                // one identifier token, so split both integer and decimal
                // scientific forms here. This check runs only in infix
                // position, leaving an ordinary bareword such as x1e3 alone.
                if (remainder.matches("[0-9][0-9_]*(?:[eE][+]?[0-9_]+)?")) {
                    // Split the token into 'x' operator and the number
                    token = LexerToken.of(LexerTokenType.OPERATOR, "x");
                    tokens.set(tokenIndex, token);
                    // Insert a new token for the number after the current position
                    LexerToken numberToken = new LexerToken(LexerTokenType.NUMBER, remainder);
                    tokens.add(tokenIndex + 1, numberToken);
                }
            }

            // If the operator is right associative (like exponentiation), parse it with lower precedence.
            if (ParserTables.RIGHT_ASSOC_OP.contains(token.text)) {
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("parseExpression `" + token.text + "` precedence: " + tokenPrecedence + " right assoc");
                left = ParseInfix.parseInfixOperation(this, left, tokenPrecedence - 1); // Parse the right side with lower precedence.
            } else {
                // Otherwise, parse it normally with the same precedence.
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("parseExpression `" + token.text + "` precedence: " + tokenPrecedence + " left assoc");
                left = ParseInfix.parseInfixOperation(this, left, tokenPrecedence);
            }
        }

        // Return the root node of the constructed expression tree.
        return left;
        } finally {
            expressionParseDepth--;
        }
    }

    /**
     * A second numeric term normally ends the current expression before
     * infix parsing is entered.  Retain Perl's three diagnostics when that
     * term begins an incomplete base literal, rather than letting the
     * statement parser reduce it to a generic syntax error.
     */
    private PerlParserException adjacentIncompleteBaseLiteralError(Node left, LexerToken token) {
        if (!(left instanceof NumberNode) || token.type != LexerTokenType.NUMBER
                || !"0".equals(token.text) || tokenIndex + 1 >= tokens.size()) {
            return null;
        }

        LexerToken prefixToken = tokens.get(tokenIndex + 1);
        if (prefixToken.type != LexerTokenType.IDENTIFIER || prefixToken.text.isEmpty()) {
            return null;
        }
        char prefixChar = Character.toLowerCase(prefixToken.text.charAt(0));
        String kind = switch (prefixChar) {
            case 'x' -> "hexadecimal";
            case 'b' -> "binary";
            case 'o' -> "octal";
            default -> null;
        };
        if (kind == null || hasBaseLiteralDigit(prefixToken.text.substring(1), prefixChar)) {
            return null;
        }

        int previous = tokenIndex - 1;
        while (previous >= 0 && tokens.get(previous).type == LexerTokenType.WHITESPACE) {
            previous--;
        }
        if (previous < 0 || tokens.get(previous).type != LexerTokenType.NUMBER
                || previous == tokenIndex - 1) {
            return null;
        }

        String literal = TokenUtils.toText(tokens, tokenIndex, tokenIndex + 1);
        String near = TokenUtils.toText(tokens, previous, tokenIndex + 1);
        String noDigitsNear = near;
        if (tokenIndex + 2 < tokens.size()) {
            LexerToken trailing = tokens.get(tokenIndex + 2);
            if (trailing.type != LexerTokenType.EOF && trailing.type != LexerTokenType.NEWLINE) {
                noDigitsNear += trailing.text;
            }
        }

        ErrorMessageUtil.SourceLocation location = ctx.errorUtil.getSourceLocationAccurate(previous);
        String at = " at " + location.fileName() + " line " + location.lineNumber();
        String message = "Number found where operator expected (Missing operator before \""
                + literal + "\"?)" + at + ", near \"" + near + "\"\n"
                + "No digits found for " + kind + " literal" + at + ", near \""
                + noDigitsNear + "\"\n"
                + "syntax error" + at + ", near \"" + near + "\"\n"
                + "Execution of " + location.fileName()
                + " aborted due to compilation errors.\n";
        return new PerlParserException(message);
    }

    private static boolean hasBaseLiteralDigit(String text, char prefix) {
        String expression = switch (prefix) {
            case 'x' -> "[0-9a-fA-F_]";
            case 'b' -> "[01_]";
            case 'o' -> "[0-7_]";
            default -> "";
        };
        return text.matches(expression + "*") && !text.replace("_", "").isEmpty();
    }

    public void throwError(String message) {
        int errorIndex = this.tokenIndex;
        if (errorIndex > 1 && tokens.get(errorIndex - 1).type == LexerTokenType.NEWLINE) {
            errorIndex -= 2;
        }
        throw new PerlCompilerException(errorIndex, message, this.ctx.errorUtil);
    }

    public void throwError(int index, String message) {
        throw new PerlCompilerException(index, message, this.ctx.errorUtil);
    }

    /**
     * Throws an error anchored at the supplied source token without the
     * normal newline rewind used for parser-cursor diagnostics.
     */
    public void throwErrorAtToken(int index, String message) {
        throw new PerlCompilerException(this.ctx.errorUtil.errorMessageAtToken(index, message));
    }

    /**
     * A source file without an encoding declaration is decoded byte-for-byte
     * when it contains invalid UTF-8.  A BEGIN block may subsequently turn on
     * the UTF-8 hint through {@code $^H}; validate the remaining raw bytes at
     * the next statement boundary, before they are interpreted as identifiers.
     */
    public void validateRemainingByteSourceUtf8() {
        if (!ctx.compilerOptions.sourceHasMalformedUtf8Bytes
                || !ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_UTF8)) {
            return;
        }
        for (int i = tokenIndex; i < tokens.size(); i++) {
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.EOF) {
                return;
            }
            for (int offset = 0; offset < token.text.length(); offset++) {
                int value = token.text.charAt(offset);
                if (value < 0x80 || value > 0xFF) {
                    continue;
                }
                ErrorMessageUtil.SourceLocation location =
                        ctx.errorUtil.getSourceLocationAccurate(i);
                String byteText = String.format("\\x%02x", value);
                String detail;
                if (value >= 0x80 && value <= 0xBF) {
                    detail = "Malformed UTF-8 character: " + byteText
                            + " (unexpected continuation byte 0x"
                            + String.format("%02x", value)
                            + ", with no preceding start byte)";
                } else {
                    int needed = value <= 0xDF ? 2
                            : value <= 0xEF ? 3
                            : value <= 0xF7 ? 4
                            : value <= 0xFB ? 5
                            : value <= 0xFD ? 6
                            : value == 0xFE ? 7 : 13;
                    int followingByte = -1;
                    outer:
                    for (int j = i; j < tokens.size(); j++) {
                        if (tokens.get(j).type == LexerTokenType.EOF) {
                            break;
                        }
                        String text = tokens.get(j).text;
                        int start = j == i ? offset + 1 : 0;
                        for (int k = start; k < text.length(); k++) {
                            followingByte = text.charAt(k);
                            break outer;
                        }
                    }
                    if (followingByte >= 0
                            && (followingByte < 0x80 || followingByte > 0xBF)) {
                        String sequence = byteText + String.format("\\x%02x", followingByte);
                        detail = "Malformed UTF-8 character: " + sequence
                                + " (unexpected non-continuation byte 0x"
                                + String.format("%02x", followingByte)
                                + ", immediately after start byte 0x"
                                + String.format("%02x", value)
                                + "; need " + needed + " bytes, got 1)";
                        String at = " at " + location.fileName() + " line "
                                + location.lineNumber() + ".";
                        String overlong = (value == 0xC0 || value == 0xC1)
                                ? "\nMalformed UTF-8 character: " + byteText
                                        + " (any UTF-8 sequence that starts with \"" + byteText
                                        + "\" is overlong which can and should be represented with a different, shorter sequence)"
                                : "";
                        String supplementalDiagnostic = overlong.isEmpty()
                                ? "" : overlong + at;
                        throw new PerlCompilerException(detail + at + supplementalDiagnostic + "\n"
                                + "Malformed UTF-8 character (fatal)" + at);
                    }
                    int available = 1;
                    for (int j = i; j < tokens.size(); j++) {
                        String text = tokens.get(j).text;
                        int start = j == i ? offset + 1 : 0;
                        for (int k = start; k < text.length(); k++) {
                            int following = text.charAt(k);
                            if (following < 0x80 || following > 0xFF) {
                                break;
                            }
                            available++;
                        }
                        if (j > i && !text.isEmpty() && text.charAt(0) < 0x80) {
                            break;
                        }
                    }
                    detail = "Malformed UTF-8 character: " + byteText
                            + " (too short; " + available + " byte"
                            + (available == 1 ? " available, need " : "s available, need ")
                            + needed + ")";
                }
                String at = " at " + location.fileName() + " line " + location.lineNumber() + ".";
                throw new PerlCompilerException(detail + at + "\n"
                        + "Malformed UTF-8 character (fatal)" + at);
            }
        }
    }

    /**
     * Throws a clean parser error that matches Perl's exact error message format
     * without additional context or stack traces.
     */
    public void throwCleanError(String message) {
        throwCleanError(this.tokenIndex, message);
    }

    public void throwCleanError(int index, String message) {
        ErrorMessageUtil.SourceLocation loc = this.ctx.errorUtil.getSourceLocationAccurate(index);
        String cleanMessage = message + " at " + loc.fileName() + " line " + loc.lineNumber() + ".";
        throw new PerlParserException(cleanMessage);
    }

    /** Report a non-identifier Unicode code point with Perl's source marker. */
    public void throwUnrecognizedCharacter(int index, String text) {
        int lineStart = index;
        while (lineStart > 0 && tokens.get(lineStart - 1).type != LexerTokenType.NEWLINE) {
            lineStart--;
        }
        StringBuilder preceding = new StringBuilder();
        for (int i = lineStart; i < index; i++) {
            preceding.append(tokens.get(i).text);
        }
        // A regex code assertion is compiled from a larger synthetic source
        // (for example ^a(?{ ... })). Perl marks only the assertion body.
        int assertionStart = preceding.lastIndexOf("(?{");
        int omittedAssertionPrefix = 0;
        if (assertionStart >= 0) {
            preceding.delete(0, assertionStart);
            omittedAssertionPrefix = assertionStart;
            // A quote-like expression inside a code assertion is reported
            // from its quote body, while an ordinary assertion retains `(?{`.
            if (preceding.length() > 3 && preceding.charAt(3) == 'q') {
                preceding.delete(0, 3);
                omittedAssertionPrefix += 3;
            }
        }
        int codePoint = text.codePointAt(0);
        int column = preceding.codePointCount(0, preceding.length()) + 1 + omittedAssertionPrefix;
        ErrorMessageUtil.SourceLocation loc = this.ctx.errorUtil.getSourceLocationAccurate(index);
        String message = "Unrecognized character \\x{" + Integer.toHexString(codePoint)
                + "}; marked by <-- HERE after " + preceding + "<-- HERE near column " + column
                + " at " + loc.fileName() + " line " + loc.lineNumber() + ".\n";
        throw new PerlParserException(message);
    }

    public void throwMissingRightCurlyOrSquareBracketError() {
        int locationIndex = this.tokenIndex;
        // A file ending in a newline has no additional source line after that
        // delimiter.  Perl attributes an EOF delimiter error to the preceding
        // physical line for loaded/script source, while eval STRING retains its
        // synthetic next-line ownership.
        if (!parsingEvalString && !"-e".equals(ctx.compilerOptions.fileName)
                && locationIndex > 1 && locationIndex < tokens.size()
                && tokens.get(locationIndex).type == LexerTokenType.EOF
                && tokens.get(locationIndex - 1).type == LexerTokenType.NEWLINE) {
            locationIndex -= 2;
        }
        ErrorMessageUtil.SourceLocation loc = this.ctx.errorUtil.getSourceLocationAccurate(locationIndex);
        String cleanMessage = "Missing right curly or square bracket at " + loc.fileName() + " line " + loc.lineNumber() + ", at end of line\n" +
                "syntax error at " + loc.fileName() + " line " + loc.lineNumber() + ", at EOF\n" +
                "Execution of " + loc.fileName() + " aborted due to compilation errors.\n";
        throw new PerlParserException(cleanMessage);
    }

    public void debugHeredocState(String location) {
        if (CompilerOptions.DEBUG_ENABLED) this.ctx.logDebug("HEREDOC_STATE [" + location + "] tokenIndex=" + tokenIndex +
                " heredocCount=" + heredocNodes.size());
    }

}
