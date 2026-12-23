package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.core.Configuration;
import org.perlonjava.frontend.analysis.ExtractValueVisitor;
import org.perlonjava.frontend.analysis.LValueVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.operators.ModuleOperators;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.operators.VersionHelper;
import org.perlonjava.runtime.debugger.DebugHooks;
import org.perlonjava.runtime.perlmodule.FilterUtilCall;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.perlmodule.Universal;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Stack;

import static org.perlonjava.frontend.parser.NumberParser.parseNumber;
import static org.perlonjava.frontend.parser.ParserNodeUtils.atUnderscoreArgs;
import static org.perlonjava.frontend.parser.ParserNodeUtils.scalarUnderscore;
import static org.perlonjava.frontend.parser.SpecialBlockParser.getCurrentScope;
import static org.perlonjava.frontend.parser.SpecialBlockParser.runSpecialBlock;
import static org.perlonjava.frontend.parser.SpecialBlockParser.setCurrentScope;
import static org.perlonjava.frontend.parser.StringParser.parseVstring;
import static org.perlonjava.runtime.operators.VersionHelper.normalizeVersion;
import static org.perlonjava.runtime.runtimetypes.WarningFlags.getLastScopeId;
import static org.perlonjava.runtime.runtimetypes.WarningFlags.clearLastScopeId;
import static org.perlonjava.runtime.perlmodule.Warnings.useWarnings;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.packageExistsCache;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/**
 * The StatementParser class is responsible for parsing various types of statements
 * in the Perl-like language, including while loops, for loops, if statements,
 * use declarations, and package declarations.
 */
public class StatementParser {
    /**
     * Postfix modifiers are parsed after their statement, but their lowering
     * evaluates the modifier condition first.  A lexical introduced by that
     * condition is visible to following source, not to references which were
     * already parsed in the preceding statement.  Preserve that source-order
     * binding on scalar references so both backends can use the original pad
     * slot when emitting the reordered AST.
     */
    private static void bindPostfixStatementLexicals(Node node,
                                                      Map<String, SymbolTable.SymbolEntry> bindings) {
        if (node == null || bindings.isEmpty()) return;
        if (node instanceof OperatorNode op) {
            if (op.operator.equals("$") && op.operand instanceof IdentifierNode identifier) {
                SymbolTable.SymbolEntry entry = bindings.get("$" + identifier.name);
                if (entry != null) op.setAnnotation("sourceOrderLexicalBinding", entry);
            }
            bindPostfixStatementLexicals(op.operand, bindings);
            return;
        }
        if (node instanceof BinaryOperatorNode binary) {
            bindPostfixStatementLexicals(binary.left, bindings);
            bindPostfixStatementLexicals(binary.right, bindings);
            return;
        }
        if (node instanceof TernaryOperatorNode ternary) {
            bindPostfixStatementLexicals(ternary.condition, bindings);
            bindPostfixStatementLexicals(ternary.trueExpr, bindings);
            bindPostfixStatementLexicals(ternary.falseExpr, bindings);
            return;
        }
        if (node instanceof IfNode conditional) {
            bindPostfixStatementLexicals(conditional.condition, bindings);
            bindPostfixStatementLexicals(conditional.thenBranch, bindings);
            bindPostfixStatementLexicals(conditional.elseBranch, bindings);
            return;
        }
        if (node instanceof BlockNode block) {
            for (Node element : block.elements) bindPostfixStatementLexicals(element, bindings);
            return;
        }
        if (node instanceof ListNode list) {
            for (Node element : list.elements) bindPostfixStatementLexicals(element, bindings);
            return;
        }
        if (node instanceof ArrayLiteralNode array) {
            for (Node element : array.elements) bindPostfixStatementLexicals(element, bindings);
            return;
        }
        if (node instanceof HashLiteralNode hash) {
            for (Node element : hash.elements) bindPostfixStatementLexicals(element, bindings);
        }
    }

    private static Map<String, SymbolTable.SymbolEntry> visibleLexicals(Parser parser) {
        Map<String, SymbolTable.SymbolEntry> visible = new HashMap<>();
        for (SymbolTable.SymbolEntry entry : parser.ctx.symbolTable.getAllVisibleVariables().values()) {
            if ("my".equals(entry.decl()) || "state".equals(entry.decl())) {
                visible.put(entry.name(), entry);
            }
        }
        return visible;
    }

    /** Hoist declarations in a postfix-when condition without moving their initializer. */
    private static Node hoistPostfixWhenConditionDeclarations(Node node, List<Node> declarations) {
        if (node instanceof BinaryOperatorNode binary) {
            if (binary.operator.equals("=") && binary.left instanceof OperatorNode declaration
                    && declaration.operator.equals("my")) {
                declarations.add(declaration);
                binary.left = declaration.operand;
            } else {
                binary.left = hoistPostfixWhenConditionDeclarations(binary.left, declarations);
            }
            binary.right = hoistPostfixWhenConditionDeclarations(binary.right, declarations);
            return binary;
        }
        if (node instanceof OperatorNode operator) {
            operator.operand = hoistPostfixWhenConditionDeclarations(operator.operand, declarations);
            return operator;
        }
        if (node instanceof ListNode list) {
            for (int i = 0; i < list.elements.size(); i++) {
                list.elements.set(i, hoistPostfixWhenConditionDeclarations(list.elements.get(i), declarations));
            }
            return list;
        }
        if (node instanceof BlockNode block) {
            for (int i = 0; i < block.elements.size(); i++) {
                block.elements.set(i, hoistPostfixWhenConditionDeclarations(block.elements.get(i), declarations));
            }
        }
        return node;
    }

    /** A declaration before switch continue establishes scope but its initializer is skipped. */
    private static void hoistPostfixWhenContinueDeclarations(Node node, List<Node> declarations) {
        if (node instanceof ListNode list) {
            for (int i = 0; i < list.elements.size(); i++) {
                Node element = list.elements.get(i);
                if (element instanceof BinaryOperatorNode assignment && assignment.operator.equals("=")
                        && assignment.left instanceof OperatorNode declaration && declaration.operator.equals("my")) {
                    declarations.add(declaration);
                    list.elements.remove(i--);
                }
            }
        }
    }

    /** Mark the source-side subtree synthesized into a given block.  Backends
     * need this provenance to distinguish a legal internal goto from a jump
     * which enters the block and skips topicalizer setup. */
    private static void markInsideGiven(Node node) {
        if (node == null) return;
        node.setAnnotation("insideGivenBlock", true);
        if (node instanceof BlockNode block) { for (Node child : block.elements) markInsideGiven(child); return; }
        if (node instanceof ListNode list) { for (Node child : list.elements) markInsideGiven(child); return; }
        if (node instanceof ArrayLiteralNode array) { for (Node child : array.elements) markInsideGiven(child); return; }
        if (node instanceof HashLiteralNode hash) { for (Node child : hash.elements) markInsideGiven(child); return; }
        if (node instanceof OperatorNode op) { markInsideGiven(op.operand); return; }
        if (node instanceof BinaryOperatorNode binary) { markInsideGiven(binary.left); markInsideGiven(binary.right); return; }
        if (node instanceof IfNode conditional) { markInsideGiven(conditional.condition); markInsideGiven(conditional.thenBranch); markInsideGiven(conditional.elseBranch); return; }
        if (node instanceof TernaryOperatorNode ternary) { markInsideGiven(ternary.condition); markInsideGiven(ternary.trueExpr); markInsideGiven(ternary.falseExpr); }
    }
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

    /**
     * Parses a while or until statement.
     *
     * @param parser The Parser instance
     * @param label  The label for the loop (can be null)
     * @return A For3Node representing the while/until loop
     */
    public static Node parseWhileStatement(Parser parser, String label) {
        LexerToken operator = TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "while" "until"

        int scopeIndex = parser.ctx.symbolTable.enterScope();
        HintHashRegistry.enterScope(); // Save compile-time %^H

        Node condition;
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
        if (TokenUtils.peek(parser).text.equals(")")) {
            // Special case for `while ()` to become `while (1)`
            condition = new NumberNode("1", parser.tokenIndex);
        } else {
            condition = parser.parseExpression(0);
        }
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");

        // Parse the body of the loop
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        Node body = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        Node continueNode = null;
        if (TokenUtils.peek(parser).text.equals("continue")) {
            TokenUtils.consume(parser);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
            continueNode = ParseBlock.parseBlock(parser);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        }

        if (operator.text.equals("until")) {
            condition = new OperatorNode("not", condition, condition.getIndex());
        }

        parser.ctx.symbolTable.exitScope(scopeIndex);
        HintHashRegistry.exitScope(); // Restore compile-time %^H
        int postBlockHintHashId = HintHashRegistry.snapshotCurrentHintHash();

        For3Node result = new For3Node(label, true, null,
                condition, null, body, continueNode, false, false, parser.tokenIndex);
        result.setAnnotation("postBlockHintHashId", postBlockHintHashId);
        return result;
    }

    /**
     * Parses a for or foreach statement.
     *
     * @param parser The Parser instance
     * @param label  The label for the loop (can be null)
     * @return A For1Node or For3Node representing the for/foreach loop
     */
    public static Node parseForStatement(Parser parser, String label) {
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "for" or "foreach"

        int scopeIndex = parser.ctx.symbolTable.enterScope();
        HintHashRegistry.enterScope(); // Save compile-time %^H

        // Parse optional loop variable
        Node varNode = null;
        LexerToken token = TokenUtils.peek(parser); // "my" "$" "(" "CORE::my"
        if (token.type == LexerTokenType.IDENTIFIER &&
                (token.text.equals("my") || token.text.equals("our") || token.text.equals("state"))) {
            // Ensure `for my $x (...)` is parsed as a variable declaration, not as `$x`.
            // This is critical for strict-vars correctness inside the loop body.
            int declIndex = parser.tokenIndex;
            parser.parsingForLoopVariable = true;
            TokenUtils.consume(parser, LexerTokenType.IDENTIFIER);
            if (token.text.equals("state") && TokenUtils.peek(parser).type == LexerTokenType.IDENTIFIER) {
                parser.throwCleanError("Missing $ on loop variable");
            }
            varNode = OperatorParser.parseVariableDeclaration(parser, token.text, declIndex, declIndex);
            parser.parsingForLoopVariable = false;
        } else if (token.type == LexerTokenType.IDENTIFIER && token.text.equals("CORE")
                && parser.tokens.get(parser.tokenIndex).text.equals("CORE")
                && parser.tokens.size() > parser.tokenIndex + 1
                && parser.tokens.get(parser.tokenIndex + 1).text.equals("::")) {
            // Handle CORE::my/our/state
            TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // CORE
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "::");
            LexerToken coreOp = TokenUtils.peek(parser);
            if (coreOp.type == LexerTokenType.IDENTIFIER &&
                    (coreOp.text.equals("my") || coreOp.text.equals("our") || coreOp.text.equals("state"))) {
                int declIndex = parser.tokenIndex;
                parser.parsingForLoopVariable = true;
                TokenUtils.consume(parser, LexerTokenType.IDENTIFIER);
                if (TokenUtils.peek(parser).type == LexerTokenType.IDENTIFIER) {
                    parser.throwCleanError("Missing $ on loop variable");
                }
                varNode = OperatorParser.parseVariableDeclaration(parser, coreOp.text, declIndex, declIndex);
                parser.parsingForLoopVariable = false;
            } else {
                parser.parsingForLoopVariable = true;
                varNode = ParsePrimary.parsePrimary(parser);
                parser.parsingForLoopVariable = false;
            }
        } else if (token.text.equals("$")) {
            parser.parsingForLoopVariable = true;
            varNode = ParsePrimary.parsePrimary(parser);
            parser.parsingForLoopVariable = false;
        } else if (token.text.equals("\\")) {
            // Handle reference loop variables: for \$x (...), for \@x (...), for \%x (...)
            // We need to parse the reference manually to avoid parsePrimary trying to parse
            // the following (...) as a function call or hash subscript.
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "\\");
            boolean previousParsingTakeReference = parser.parsingTakeReference;
            parser.parsingTakeReference = true;
            parser.parsingForLoopVariable = true;
            Node operand;
            try {
                operand = ParsePrimary.parsePrimary(parser);
            } finally {
                parser.parsingForLoopVariable = false;
                parser.parsingTakeReference = previousParsingTakeReference;
            }
            varNode = new OperatorNode("\\", operand, parser.tokenIndex);
        }

        if (varNode instanceof OperatorNode declaration && declaration.operator.equals("our")
                && declaration.operand instanceof ListNode) {
            parser.throwCleanError("Missing $ on loop variable");
        }

        validateDeclaredReferenceForeachVariables(parser, varNode);

        // A foreach iterator may be a scalar, an aggregate, or a declared
        // reference, but never a typeglob.  Parsing `our *name` as a normal
        // declaration leaves the later loop-header parser with an unrelated
        // syntax error.  Perl diagnoses the missing scalar sigil instead.
        if (varNode instanceof OperatorNode declaration
                && (declaration.operator.equals("my") || declaration.operator.equals("our")
                    || declaration.operator.equals("state"))
                && declaration.operand instanceof OperatorNode target
                && target.operator.equals("*")) {
            parser.throwCleanError("Missing $ on loop variable");
        }

        // If we didn't parse a loop variable, Perl expects the '(' of the for(..) header next.
        // When something else appears (e.g. a bare identifier), perl5 reports:
        //   Missing $ on loop variable ...
        if (varNode == null) {
            LexerToken afterVar = TokenUtils.peek(parser);
            if (!afterVar.text.equals("(")) {
                parser.throwCleanError("Missing $ on loop variable " + afterVar.text);
            }
        }

        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");

        // Parse the initialization part
        Node initialization = null;
        if (!TokenUtils.peek(parser).text.equals(";")) {
            if (TokenUtils.peek(parser).text.equals(")")) {
                initialization = new ListNode(parser.tokenIndex);
            } else {
                initialization = parser.parseExpression(0);
            }

            token = TokenUtils.peek(parser);
            if (token.text.equals(")")) {
                // 1-argument for loop (foreach-like)
                Node node = parseOneArgumentForLoop(parser, label, varNode, initialization);
                parser.ctx.symbolTable.exitScope(scopeIndex);
                HintHashRegistry.exitScope(); // Restore compile-time %^H
                if (node instanceof AbstractNode an) {
                    an.setAnnotation("postBlockHintHashId", HintHashRegistry.snapshotCurrentHintHash());
                }
                return node;
            }
        }

        // 3-argument for loop
        Node node = parseThreeArgumentForLoop(parser, label, varNode, initialization);
        parser.ctx.symbolTable.exitScope(scopeIndex);
        HintHashRegistry.exitScope(); // Restore compile-time %^H
        if (node instanceof AbstractNode an) {
            an.setAnnotation("postBlockHintHashId", HintHashRegistry.snapshotCurrentHintHash());
        }
        return node;
    }

    /**
     * Perl limits foreach iterator declarations to 256 variables when any
     * declaration is a declared reference, and permits a declared-reference
     * iterator only among the first 24 variables.
     */
    private static void validateDeclaredReferenceForeachVariables(Parser parser, Node variable) {
        if (!(variable instanceof OperatorNode declaration)
                || !(declaration.operator.equals("my")
                || declaration.operator.equals("our")
                || declaration.operator.equals("state"))
                || !(declaration.operand instanceof ListNode variables)) {
            return;
        }

        int declaredReferenceIndex = -1;
        for (int i = 0; i < variables.elements.size(); i++) {
            Node item = variables.elements.get(i);
            if (item instanceof AbstractNode annotated
                    && annotated.getBooleanAnnotation("isDeclaredReference")) {
                declaredReferenceIndex = i;
                if (i >= 24) {
                    parser.throwCleanError("Cannot use declared reference iterator variables in foreach loop past the 24th variable");
                }
            }
        }
        if (declaredReferenceIndex >= 0 && variables.elements.size() > 256) {
            parser.throwCleanError("Cannot use more than 256 iterator variables on a foreach loop if any are declared refs");
        }
    }

    /**
     * Helper method to parse a one-argument for loop (foreach-like).
     */
    private static Node parseOneArgumentForLoop(Parser parser, String label, Node varNode, Node initialization) {
        TokenUtils.consume(parser); // Consume ")"

        // Parse the body of the loop
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        String previousForbiddenContext = parser.futureAsyncAwaitForbiddenContext;
        if (parser.parsingFutureAsyncAwaitSub && !isLexicalForeachVariable(varNode)) {
            parser.futureAsyncAwaitForbiddenContext =
                    "foreach on non-lexical iterator variable";
        }
        Node body;
        boolean loopTopicalizer = isTopicalizerLoopVariable(varNode)
                && parser.ctx.symbolTable.isFeatureCategoryEnabled("switch");
        if (loopTopicalizer) {
            parser.parsingGivenDepth++;
            parser.parsingLoopTopicalizerDepth++;
        }
        try {
            parser.parsingRuntimeLoopBodyDepth++;
            body = ParseBlock.parseBlock(parser);
        } finally {
            parser.parsingRuntimeLoopBodyDepth--;
            if (loopTopicalizer) {
                parser.parsingGivenDepth--;
                parser.parsingLoopTopicalizerDepth--;
            }
            parser.futureAsyncAwaitForbiddenContext = previousForbiddenContext;
        }
        // A foreach whose iterator topicalizes $_ accepts when/default just
        // like given.  Its implicit when exit ends the switch dispatch for
        // this iteration, not the enclosing foreach loop.  Keep that target
        // explicit so backends can distinguish it from source `last`/`next`.
        if (loopTopicalizer && body instanceof BlockNode block) {
            block.isLoop = true;
            block.setAnnotation("topicalizerLoopBody", true);
        }
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        // Parse optional continue block
        Node continueNode = null;
        if (TokenUtils.peek(parser).text.equals("continue")) {
            TokenUtils.consume(parser);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
            parser.parsingRuntimeLoopBodyDepth++;
            try {
                continueNode = ParseBlock.parseBlock(parser);
            } finally {
                parser.parsingRuntimeLoopBodyDepth--;
            }
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        }

        // Use $_ as the default loop variable if not specified
        if (varNode == null) {
            varNode = scalarUnderscore(parser);  // $_
        }

        if (varNode instanceof OperatorNode operatorNode && operatorNode.operator.equals("$")) {
            if (operatorNode.operand instanceof IdentifierNode identifierNode) {
                String identifier = identifierNode.name;
                int varIndex = parser.ctx.symbolTable.getVariableIndex("$" + identifier);
                if (varIndex == -1) {
                    // Is global variable
                    String fullName = NameNormalizer.normalizeVariableName(identifier, parser.ctx.symbolTable.getCurrentPackage());
                    identifierNode.name = fullName;

                    // Mark the For1Node so the emitter knows to evaluate list before local
                    // This ensures list is evaluated while $_ still has its parent scope value
                    For1Node forNode = new For1Node(label, true, varNode, initialization, body, continueNode, parser.tokenIndex);
                    forNode.needsArrayOfAlias = true;  // Signal emitter to use array of aliases
                    return new BlockNode(
                            List.of(
                                    new OperatorNode("local", varNode, parser.tokenIndex),
                                    forNode
                            ), parser.tokenIndex);
                }
            }
        }

        return new For1Node(label, true, varNode, initialization, body, continueNode, parser.tokenIndex);
    }

    private static boolean isLexicalForeachVariable(Node varNode) {
        return varNode instanceof OperatorNode operator
                && (operator.operator.equals("my") || operator.operator.equals("state"));
    }

    private static boolean isTopicalizerLoopVariable(Node varNode) {
        if (varNode == null) return true;
        return varNode instanceof OperatorNode variable
                && variable.operator.equals("$")
                && variable.operand instanceof IdentifierNode identifier
                && identifier.name.equals("_");
    }

    /**
     * Helper method to parse a three-argument for loop.
     */
    private static Node parseThreeArgumentForLoop(Parser parser, String label, Node varNode, Node initialization) {
        if (varNode != null) {
            throw new PerlCompilerException(parser.tokenIndex, "Syntax error", parser.ctx.errorUtil);
        }

        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ";");

        // Parse the condition part
        Node condition = null;
        if (!TokenUtils.peek(parser).text.equals(";")) {
            condition = parser.parseExpression(0);
        }
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ";");

        // Parse the increment part
        Node increment = null;
        if (!TokenUtils.peek(parser).text.equals(")")) {
            increment = parser.parseExpression(0);
        }
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");

        // Parse the body of the loop
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        Node body = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        // 3-argument for doesn't have a continue block

        return new For3Node(label, true, initialization,
                condition, increment, body, null, false, false, parser.tokenIndex);
    }

    /**
     * Parses an if, unless, or elsif statement.
     *
     * @param parser The Parser instance
     * @return An IfNode representing the if/unless/elsif statement
     */
    public static Node parseIfStatement(Parser parser) {
        return parseIfStatementInternal(parser, true);
    }

    /**
     * Internal helper for parsing if/unless/elsif statements.
     * The enterNewScope parameter controls whether to enter a new scope.
     * For 'if' and 'unless', we enter a new scope; for 'elsif', we don't
     * (to match Perl's behavior where elsif conditions are in the same scope as the if condition).
     *
     * @param parser The Parser instance
     * @param enterNewScope Whether to enter a new scope before parsing
     * @return An IfNode representing the if/unless/elsif statement
     */
    private static Node parseIfStatementInternal(Parser parser, boolean enterNewScope) {
        int statementStartIndex = parser.tokenIndex;
        LexerToken operator = TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "if", "unless", "elsif"

        // Enter a new scope for 'if' and 'unless' (but not for 'elsif' which is part of the same chain)
        int scopeIndex = -1;
        if (enterNewScope) {
            scopeIndex = parser.ctx.symbolTable.enterScope();
            HintHashRegistry.enterScope(); // Save compile-time %^H
        }

        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
        Node condition = parser.parseExpression(0);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        BlockNode thenBranch = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        Node elseBranch = null;
        LexerToken token = TokenUtils.peek(parser);
        if (token.text.equals("else")) {
            TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "else"
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
            elseBranch = ParseBlock.parseBlock(parser);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        } else if (token.text.equals("elsif")) {
            // Don't enter new scope for elsif - it's in the same scope as the if condition
            elseBranch = parseIfStatementInternal(parser, false);
        }

        // Exit the scope if we entered one
        if (enterNewScope) {
            parser.ctx.symbolTable.exitScope(scopeIndex);
            HintHashRegistry.exitScope(); // Restore compile-time %^H
        }

        IfNode result = new IfNode(operator.text, condition, thenBranch, elseBranch, parser.tokenIndex);
        // An elsif is parsed as the previous if's else branch rather than as a
        // top-level block statement. Preserve its own COP start so calls in its
        // condition do not inherit the preceding branch's line.
        if (!enterNewScope) {
            result.setAnnotation("statementStartIndex", statementStartIndex);
        }
        // A lexical declaration in the condition owns the next COP in Perl, so
        // the first standalone call reports the conditional's source line.
        // Ordinary conditions keep the call's own line (see op/caller.t).
        if (!thenBranch.elements.isEmpty()
                && thenBranch.elements.get(0) instanceof BinaryOperatorNode first
                && "(".equals(first.operator)
                && conditionContainsLexicalDeclaration(condition)) {
            first.setAnnotation("callerLineTokenOverride", statementStartIndex);
        }
        if (enterNewScope) {
            result.setAnnotation("postBlockHintHashId", HintHashRegistry.snapshotCurrentHintHash());
        }
        return result;
    }

    private static boolean conditionContainsLexicalDeclaration(Node node) {
        if (node instanceof OperatorNode operatorNode) {
            if ("my".equals(operatorNode.operator) || "state".equals(operatorNode.operator)) {
                return true;
            }
            return conditionContainsLexicalDeclaration(operatorNode.operand);
        }
        if (node instanceof BinaryOperatorNode binaryNode) {
            return conditionContainsLexicalDeclaration(binaryNode.left)
                    || conditionContainsLexicalDeclaration(binaryNode.right);
        }
        if (node instanceof ListNode listNode) {
            for (Node element : listNode.elements) {
                if (conditionContainsLexicalDeclaration(element)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Parses a try-catch-finally statement.
     *
     * @param parser The Parser instance
     * @return A TryNode representing the try-catch-finally statement
     */
    public static Node parseTryStatement(Parser parser) {
        int index = parser.tokenIndex;
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "try"

        // Parse the try block
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        Node tryBlock = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        List<TryCatchClause> catchClauses = new java.util.ArrayList<>();
        while (TokenUtils.peek(parser).text.equals("catch")) {
            int clauseIndex = parser.tokenIndex;
            TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // catch
            Node predicate = null;
            if (!TokenUtils.peek(parser).text.equals("{")) {
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
                LexerToken catchToken = TokenUtils.peek(parser);
                if (catchToken.type == LexerTokenType.IDENTIFIER
                        && (catchToken.text.equals("my") || catchToken.text.equals("our")
                        || catchToken.text.equals("state"))) {
                    var location = parser.ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
                    String near = "(" + catchToken.text;
                    String at = " at " + location.fileName() + " line " + location.lineNumber();
                    throw new PerlParserException("Can't redeclare catch variable as \""
                            + catchToken.text + "\"" + at + ", near \"" + near + "\"\n"
                            + "syntax error" + at + ", near \"" + near + " \"\n");
                }
                boolean savedParsingDeclaration = parser.parsingDeclaration;
                boolean isaFeatureWasEnabled = parser.ctx.symbolTable.isFeatureCategoryEnabled("isa");
                parser.parsingDeclaration = true;
                if (!isaFeatureWasEnabled) parser.ctx.symbolTable.enableFeatureCategory("isa");
                try {
                    predicate = parser.parseExpression(0);
                } finally {
                    parser.parsingDeclaration = savedParsingDeclaration;
                    if (!isaFeatureWasEnabled) parser.ctx.symbolTable.disableFeatureCategory("isa");
                }
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
            } else if (!parser.ctx.symbolTable.syntaxKeywordTryAllowsUnboundCatch()) {
                var location = parser.ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
                String message = parser.ctx.symbolTable.syntaxKeywordTryRequiresCatchVariable()
                        ? "Expected (VAR) for catch " : "catch block requires a (VAR) at ";
                throw new PerlParserException(message
                        + location.fileName() + " line " + location.lineNumber() + ".\n");
            }

            Node catchParameter = predicate;
            Node filterExpression = null;
            if (predicate instanceof BinaryOperatorNode condition
                    && (condition.operator.equals("isa") || condition.operator.equals("=~"))) {
                catchParameter = condition.left;
                filterExpression = predicate;
            }
            boolean validCatchParameter = catchParameter instanceof OperatorNode catchOp
                    && "$@%".contains(catchOp.operator)
                    && catchOp.operand instanceof IdentifierNode;
            if (predicate != null && !validCatchParameter) {
                var location = parser.ctx.errorUtil.getSourceLocationAccurate(clauseIndex);
                throw new PerlParserException("catch condition must use a scalar variable at "
                        + location.fileName() + " line " + location.lineNumber() + ".\n");
            }
            if (filterExpression != null
                    && (!(catchParameter instanceof OperatorNode catchOp)
                        || !"$".equals(catchOp.operator))) {
                var location = parser.ctx.errorUtil.getSourceLocationAccurate(clauseIndex);
                throw new PerlParserException("typed catch condition requires a scalar variable at "
                        + location.fileName() + " line " + location.lineNumber() + ".\n");
            }

            int catchScopeIndex = -1;
            if (validCatchParameter) {
                OperatorNode catchOp = (OperatorNode) catchParameter;
                IdentifierNode catchId = (IdentifierNode) catchOp.operand;
                catchScopeIndex = parser.ctx.symbolTable.enterScope();
                parser.ctx.symbolTable.addVariable(catchOp.operator + catchId.name, "my", null);
            }
            try {
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
                Node catchBlock = ParseBlock.parseBlock(parser);
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                catchClauses.add(new TryCatchClause(
                        catchParameter, filterExpression, catchBlock, clauseIndex));
            } finally {
                if (catchScopeIndex >= 0) parser.ctx.symbolTable.exitScope(catchScopeIndex);
            }
        }
        // Parse the optional finally block
        Node finallyBlock = null;
        int warningIndex = index;
        if (TokenUtils.peek(parser).text.equals("finally")) {
            warningIndex = parser.tokenIndex;
            if (!parser.ctx.symbolTable.syntaxKeywordTryAllowsFinally()) {
                var location = parser.ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
                throw new PerlParserException("finally {} is not permitted here at "
                        + location.fileName() + " line " + location.lineNumber() + ".\n");
            }
            TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // finally
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
            finallyBlock = ParseBlock.parseBlock(parser);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        }

        if (catchClauses.isEmpty() && finallyBlock == null) {
            var location = parser.ctx.errorUtil.getSourceLocationAccurate(index);
            throw new PerlParserException("try statement requires a catch or finally clause at "
                    + location.fileName() + " line " + location.lineNumber() + ".\n");
        }

        if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::try")) {
            WarnDie.warn(
                    new RuntimeScalar("try/catch/finally is experimental"),
                    new RuntimeScalar(parser.ctx.errorUtil.warningLocation(warningIndex)));
        }

        TryNode tryNode = new TryNode(tryBlock, catchClauses, finallyBlock, index);
        // A return inside core try/catch returns from the containing
        // subroutine. Keep try/catch without finally inline; lowering it
        // through an anonymous wrapper traps that return in the wrapper
        // and lets execution incorrectly continue after the try statement.
        // Async bodies also stay inline so await suspends the owning frame.
        if (finallyBlock == null || parser.parsingFutureAsyncAwaitSub) {
            return tryNode;
        }

        // The generated wrapper is internal syntax for the try expression.
        // Let it accept lvalue contexts so :lvalue subs can return aliases
        // through try { ... } without failing the subroutine lvalue check.
        SubroutineNode wrapper = new SubroutineNode(null, null, List.of("lvalue"),
                new BlockNode(List.of(tryNode), index), false, index);
        wrapper.setAnnotation("tryExpressionWrapper", true);
        return new BinaryOperatorNode("->", wrapper,
            atUnderscoreArgs(parser),
            index);
    }

    /**
     * Parses a defer statement.
     * <p>
     * defer { BLOCK }
     * <p>
     * The defer block is registered to execute when the enclosing scope exits,
     * regardless of how it exits (normal flow, return, exception, etc.).
     *
     * @param parser The Parser instance
     * @return A DeferNode representing the defer statement
     */
    public static Node parseDeferStatement(Parser parser) {
        int index = parser.tokenIndex;
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "defer"

        // Emit experimental warning if warnings are enabled
        if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::defer")) {
            try {
                WarnDie.warn(
                        new RuntimeScalar("defer is experimental"),
                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(index))
                );
            } catch (Exception e) {
                // If warning system isn't initialized yet, fall back to System.err
                System.err.println("defer is experimental" + parser.ctx.errorUtil.warningLocation(index) + ".");
            }
        }

        // Parse the defer block
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        Node deferBlock = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        parser.parsedDefer = true;
        return new DeferNode(deferBlock, index);
    }

    /** Parse Future::AsyncAwait's experimental cancellation-only block. */
    public static Node parseCancelStatement(Parser parser) {
        int index = parser.tokenIndex;
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "CANCEL"
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        Node cancelBlock = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        DeferNode result = new DeferNode(cancelBlock, index);
        result.setAnnotation("futureAsyncAwaitCancel", true);
        parser.parsedDefer = true;
        return result;
    }

    /**
     * Parses a when statement (part of given/when feature from Perl 5.10).
     * <p>
     * when(COND) { BLOCK }  becomes:  if ($_ ~~ COND) { BLOCK }
     *
     * @param parser The Parser instance
     * @return A Node representing the when statement as an if statement with smartmatch
     */
    public static Node parseWhenStatement(Parser parser) {
        int index = parser.tokenIndex;
        if (parser.parsingGivenDepth == 0) {
            parser.throwCleanError(index, "Can't \"when\" outside a topicalizer");
        }
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "when"

        // Parse the when condition (can be parenthesized or not)
        Node whenCondition;
        if (TokenUtils.peek(parser).text.equals("(")) {
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
            whenCondition = parser.parseExpression(0);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        } else {
            whenCondition = parser.parseExpression(0);
        }

        // Parse the when block
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        BlockNode whenBlock = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        // A CORE::continue code reference produces a non-local switch marker.
        // Keep the when block as a dispatch boundary so that marker resumes
        // after this clause without escaping the whole given block.
        whenBlock.setAnnotation("switchContinueTarget", true);

        // After a successful match, Perl returns the value of the when block
        // and implicitly leaves the enclosing given block. Keep the final
        // expression attached to our synthetic last so the backends can carry
        // that value across the control-flow jump instead of compiling it in
        // void context and replacing it with undef.
        Node whenResult = null;
        boolean explicitLoopControl = false;
        boolean continueWhen = false;
        // `continue` transfers immediately to the next when/default clause;
        // any following source statements are unreachable. Detect it before
        // choosing a final expression, since code such as `continue; 456`
        // must not turn 456 into the implicit given result.
        for (int i = 0; i < whenBlock.elements.size(); i++) {
            Node element = whenBlock.elements.get(i);
            if (element instanceof AbstractNode annotated
                    && annotated.getBooleanAnnotation("whenContinue")) {
                whenBlock.elements.subList(i, whenBlock.elements.size()).clear();
                continueWhen = true;
                break;
            }
        }
        for (int i = whenBlock.elements.size() - 1; !continueWhen && i >= 0; i--) {
            Node element = whenBlock.elements.get(i);
            if (element != null) {
                whenResult = element;
                // `continue` is normalized to `next` by CoreOperatorResolver,
                // but in a when clause it means switch fall-through rather
                // than loop control.  Drop it so the following when/default
                // clause remains reachable. Other loop controls must stay in
                // the body rather than becoming an implicit result.
                continueWhen = element instanceof AbstractNode annotated
                        && annotated.getBooleanAnnotation("whenContinue");
                explicitLoopControl = element instanceof OperatorNode control
                        && (control.operator.equals("last")
                        || control.operator.equals("next")
                        || control.operator.equals("redo"));
                if (continueWhen || !explicitLoopControl) {
                    whenBlock.elements.remove(i);
                }
                break;
            }
        }
        if (continueWhen || explicitLoopControl) {
            return new IfNode("if", whenIsBoolean(whenCondition) ? whenCondition
                    : new BinaryOperatorNode("~~",
                    new OperatorNode("$", new IdentifierNode("_", index), index),
                    whenCondition, index), whenBlock, null, index);
        }
        if (whenResult == null) {
            whenResult = new OperatorNode("undef", new ListNode(index), index);
        }
        // The final expression is moved to the synthetic last annotation and
        // is therefore no longer reachable from the enclosing given block by
        // ordinary tree traversal.  Preserve its lexical provenance for goto
        // entry validation in the backends.
        whenResult.setAnnotation("insideGivenBlock", true);
        OperatorNode implicitLast = new OperatorNode("last", new ListNode(index), index);
        implicitLast.setAnnotation("implicitGivenLast", true);
        // Store the value out-of-band so generic visitors never mistake it for
        // a user-written dynamic label expression on `last EXPR`.
        implicitLast.setAnnotation("implicitGivenResult", whenResult);
        whenBlock.elements.add(implicitLast);

        // Determine whether to smart-match against $_ or use the value directly.
        // Per perlsyn, when(EXPR) skips the implicit `$_ ~~` and uses EXPR
        // as a boolean for these exceptional forms:
        //   - comparison operators (==, !=, <, >, <=, >=, <=>, eq, ne, lt, gt, le, ge, cmp)
        //   - boolean combinators (&&, ||, //, and, or, xor)
        //   - regex bind/no-bind (=~, !~) or a bare m// at top level
        //   - negation (!EXPR, not EXPR)
        //   - defined / exists
        Node ifCondition;
        if (whenIsBoolean(whenCondition)) {
            ifCondition = whenCondition;
        } else {
            // Create smartmatch condition: $_ ~~ whenCondition
            Node dollarUnderscore = new OperatorNode("$",
                    new IdentifierNode("_", index),
                    index);
            ifCondition = new BinaryOperatorNode("~~",
                    dollarUnderscore,
                    whenCondition,
                    index);
        }

        // A false when contributes an empty list, unlike a plain if without
        // an else (which returns its false condition).  This distinction is
        // observable when the given block is embedded in a list; scalar
        // context naturally turns the empty list into undef.
        return new IfNode("if", ifCondition, whenBlock, new ListNode(index), index);
    }

    /**
     * Returns true when the given when-expression should be treated as a
     * plain boolean test rather than a smart-match against $_.
     */
    private static boolean whenIsBoolean(Node node) {
        if (node instanceof BinaryOperatorNode b) {
            if (b.operator.equals("eof")) {
                return true;
            }
            if (b.operator.equals("->")) {
                // Method calls in when() are predicates; their return values
                // are not smartmatch RHS operands.
                return true;
            }
            if (b.operator.equals("(") && b.left instanceof OperatorNode call
                    && call.operator.equals("&")
                    && call.getBooleanAnnotation("directNamedCall")) {
                // Ordinary direct calls are predicates. Compile-time
                // constant subs are values in when(), however, and their
                // result must be smartmatched against the topic (including 0).
                Object parseTimeRef = call.getAnnotation("parseTimeCodeRef");
                if (parseTimeRef instanceof RuntimeScalar scalar
                        && scalar.value instanceof RuntimeCode code
                        && (code.isConstantCv || code.constantValue != null)) {
                    return false;
                }
                return true;
            }
            return switch (b.operator) {
                case "==", "!=", "<", ">", "<=", ">=", "<=>",
                     "eq", "ne", "equ", "neu", "lt", "gt", "le", "ge", "cmp",
                     "..", "...",
                     "=~", "!~" -> true;
                case "&&", "||", "//", "and", "or", "xor" ->
                        logicalWhenIsBoolean(b);
                default -> false;
            };
        }
        if (node instanceof OperatorNode o) {
            return switch (o.operator) {
                // A bare m// in when is evaluated against the localized $_.
                // Wrapping its boolean result in $_ ~~ ... would compare the
                // topic to 0/1 instead of performing the regex predicate.
                case "!", "not", "defined", "exists", "matchRegex",
                     "-b", "-c", "-d", "-e", "-f", "-g", "-k", "-l",
                     "-o", "-p", "-r", "-s", "-S", "-t", "-u", "-w",
                     "-x", "-z", "-M", "-A", "-C" -> true;
                default -> false;
            };
        }
        return false;
    }

    /**
     * Perl does not make a logical expression a {@code when} predicate merely
     * because it contains a boolean operator.  For example,
     * {@code when((1 == 1) && "bar")} remains a smartmatch against "bar".
     * A logical expression is a predicate when it depends on the topic or on
     * a capture produced from the topic.
     */
    private static boolean logicalWhenIsBoolean(BinaryOperatorNode node) {
        return containsTopicOrCapture(node);
    }

    private static boolean containsTopicOrCapture(Node node) {
        if (node == null) return false;
        if (node instanceof OperatorNode operator) {
            if (operator.operator.equals("$") && operator.operand instanceof IdentifierNode identifier) {
                String name = identifier.name;
                if (name.equals("_") || name.matches("[0-9]+")) return true;
            }
            return containsTopicOrCapture(operator.operand);
        }
        if (node instanceof BinaryOperatorNode binary) {
            return containsTopicOrCapture(binary.left) || containsTopicOrCapture(binary.right);
        }
        if (node instanceof ListNode list) {
            for (Node element : list.elements) if (containsTopicOrCapture(element)) return true;
        }
        return false;
    }


    /**
     * Parses a default statement (part of given/when feature from Perl 5.10).
     * <p>
     * default { BLOCK }  just returns the BLOCK (it's like an else clause)
     *
     * @param parser The Parser instance
     * @return A BlockNode representing the default block
     */
    public static Node parseDefaultStatement(Parser parser) {
        int index = parser.tokenIndex;
        if (parser.parsingGivenDepth == 0) {
            parser.throwCleanError(index, "Can't \"default\" outside a topicalizer");
        }
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "default"

        // Parse the default block
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        BlockNode defaultBlock = ParseBlock.parseBlock(parser);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        // Like a matching when clause, default supplies the given expression's
        // value and terminates the switch. Without this synthetic last a
        // following statement in the given block overwrites default's result.
        Node defaultResult = null;
        for (int i = defaultBlock.elements.size() - 1; i >= 0; i--) {
            Node element = defaultBlock.elements.get(i);
            if (element != null) {
                defaultResult = element;
                defaultBlock.elements.remove(i);
                break;
            }
        }
        if (defaultResult == null) {
            defaultResult = new OperatorNode("undef", new ListNode(index), index);
        }
        defaultResult.setAnnotation("insideGivenBlock", true);
        OperatorNode implicitLast = new OperatorNode("last", new ListNode(index), index);
        implicitLast.setAnnotation("implicitGivenLast", true);
        implicitLast.setAnnotation("implicitGivenResult", defaultResult);
        defaultBlock.elements.add(implicitLast);

        return defaultBlock;
    }

    /** Parse an expression followed by Perl's postfix {@code when} modifier. */
    public static Node parseWhenModifier(Parser parser, Node expression) {
        int index = parser.tokenIndex;
        if (parser.parsingGivenDepth == 0) {
            parser.throwCleanError(index, "Can't \"when\" outside a topicalizer");
        }
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // when
        Map<String, SymbolTable.SymbolEntry> lexicalsBeforeCondition = visibleLexicals(parser);
        Node condition;
        if (TokenUtils.peek(parser).text.equals("(")) {
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
            condition = parser.parseExpression(0);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        } else {
            condition = parser.parseExpression(0);
        }
        List<Node> hoistedDeclarations = new ArrayList<>();
        condition = hoistPostfixWhenConditionDeclarations(condition, hoistedDeclarations);
        Map<String, SymbolTable.SymbolEntry> sourceOrderBindings = new HashMap<>();
        for (Map.Entry<String, SymbolTable.SymbolEntry> entry : lexicalsBeforeCondition.entrySet()) {
            SymbolTable.SymbolEntry after = parser.ctx.symbolTable.getSymbolEntry(entry.getKey());
            if (after != null && after.index() != entry.getValue().index()) {
                sourceOrderBindings.put(entry.getKey(), entry.getValue());
                // Backends revisit the completed symbol table while emitting,
                // so retain the earlier declaration's parser-assigned pad slot
                // as well as its references.  The later condition declaration
                // will then allocate its own slot when it is emitted.
                if (entry.getValue().ast() != null) {
                    entry.getValue().ast().setAnnotation("sourceOrderLexicalSlot", entry.getValue().index());
                }
            }
        }
        bindPostfixStatementLexicals(expression, sourceOrderBindings);
        // Postfix when has the same implicit given exit as a braced when.
        // A source `continue` is the exception: it falls through to the next
        // switch clause, so remove it (and unreachable trailing expressions)
        // rather than compiling it as an ordinary loop `next`.
        boolean continueWhen = removeWhenContinue(expression);
        boolean directContinue = expression instanceof AbstractNode annotated
                && annotated.getBooleanAnnotation("whenContinue");
        if (continueWhen) {
            hoistPostfixWhenContinueDeclarations(expression, hoistedDeclarations);
        }
        List<Node> bodyElements = new ArrayList<>();
        if (continueWhen) {
            // A bare `continue when CONDITION` is itself the marker.  There
            // is no containing statement-order node from which
            // removeWhenContinue() can remove it, so retaining it would emit
            // an ordinary `next` and incorrectly advance an enclosing loop.
            // Nested expressions retain their prefix side effects.
            if (!directContinue) {
                bodyElements.add(expression);
            }
        } else {
            // The synthetic last evaluates its annotation; retaining the
            // expression in the body would run side effects twice.
            expression.setAnnotation("insideGivenBlock", true);
            OperatorNode implicitLast = new OperatorNode("last", new ListNode(index), index);
            implicitLast.setAnnotation("implicitGivenLast", true);
            implicitLast.setAnnotation("implicitGivenResult", expression);
            bodyElements.add(implicitLast);
        }
        BlockNode body = new BlockNode(bodyElements, index, parser);
        Node ifCondition = whenIsBoolean(condition) ? condition
                : new BinaryOperatorNode("~~",
                        new OperatorNode("$", new IdentifierNode("_", index), index),
                        condition, index);
        Node result = new IfNode("if", ifCondition, body, new ListNode(index), index);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ";");
        if (hoistedDeclarations.isEmpty()) return result;
        hoistedDeclarations.add(result);
        return new ListNode(hoistedDeclarations, index);
    }

    /**
     * Removes a switch {@code continue} and source statements after it from a
     * postfix-when expression.  The parser represents comma-separated source
     * expressions as ListNodes and {@code do { ... }} with nested blocks, so
     * walk statement-order containers and truncate at the first marker.
     */
    private static boolean removeWhenContinue(Node node) {
        if (node == null) return false;
        if (node instanceof AbstractNode annotated
                && annotated.getBooleanAnnotation("whenContinue")) {
            return true;
        }
        if (node instanceof BlockNode block) {
            return removeWhenContinueFromElements(block.elements);
        }
        if (node instanceof ListNode list) {
            return removeWhenContinueFromElements(list.elements);
        }
        if (node instanceof OperatorNode operator) {
            return removeWhenContinue(operator.operand);
        }
        if (node instanceof BinaryOperatorNode binary) {
            return removeWhenContinue(binary.left) || removeWhenContinue(binary.right);
        }
        return false;
    }

    private static boolean removeWhenContinueFromElements(List<Node> elements) {
        for (int i = 0; i < elements.size(); i++) {
            if (removeWhenContinue(elements.get(i))) {
                elements.subList(i, elements.size()).clear();
                return true;
            }
        }
        return false;
    }

    /**
     * Parses a given-when statement (deprecated feature from Perl 5.10).
     * <p>
     * Transforms:
     * given(EXPR) { when(COND1) { BLOCK1 } when(COND2) { BLOCK2 } default { BLOCK3 } }
     * <p>
     * Into AST equivalent of {@code local $_ = EXPR} followed by the
     * when/default statements.  A scalar assignment whose left hand side is
     * an assignable cell uses the existing one-pass topicalizing foreach
     * lowering instead, preserving Perl's alias semantics for tied scalars.
     * <p>
     * Where when/default are parsed as regular statements that check $_.
     *
     * @param parser The Parser instance
     * @return A Node representing the given-when statement as transformed AST
     */
    public static Node parseGivenStatement(Parser parser) {
        int index = parser.tokenIndex;
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER); // "given"

        int scopeIndex = parser.ctx.symbolTable.enterScope();
        HintHashRegistry.enterScope(); // Save compile-time %^H
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
        Node condition = parser.parseExpression(0);
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");

        // Parse the block containing when/default statements
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");

        // Parse the entire block content as a normal block
        // This handles regular statements as well as when/default
        parser.parsingGivenDepth++;
        BlockNode blockContent;
        try {
            blockContent = ParseBlock.parseBlock(parser);
        } finally {
            parser.parsingGivenDepth--;
        }

        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

        parser.ctx.symbolTable.exitScope(scopeIndex);
        HintHashRegistry.exitScope(); // Restore compile-time %^H
        int postBlockHintHashId = HintHashRegistry.snapshotCurrentHintHash();

        // Create the given body first.  It remains an implicit-when target so
        // `last` inserted by a matching when leaves this body rather than an
        // enclosing source loop.
        List<Node> statements = new ArrayList<>();
        Node dollarUnderscore = new OperatorNode("$",
                new IdentifierNode("_", index),
                index);
        // Add all the statements from the block
        markInsideGiven(blockContent);
        statements.addAll(blockContent.elements);

        BlockNode givenBlock = new BlockNode(statements, index, parser);
        givenBlock.setAnnotation("givenBlock", true);
        parser.parsedGiven = true;
        // Mark as a loop block so that the implicit `last` emitted by each
        // when-clause breaks out of this given-block instead of escaping
        // to an outer loop or the program top level.
        givenBlock.isLoop = true;
        givenBlock.setAnnotation("postBlockHintHashId", postBlockHintHashId);

        if (usesAssignableGivenTopic(condition)) {
            // For1Node emits its BlockNode body inline.  Reuse the explicit
            // topicalizer marker so both backends install the switch dispatch
            // boundary around that inlined body.
            givenBlock.setAnnotation("topicalizerLoopBody", true);
            For1Node topicalizer = new For1Node(null, false, dollarUnderscore,
                    condition, givenBlock, null, index);
            topicalizer.needsArrayOfAlias = true;
            return new BlockNode(List.of(
                    new OperatorNode("local", dollarUnderscore, index),
                    topicalizer), index, parser);
        }

        // Preserve the ordinary given lowering for rvalues, declarations,
        // list expressions, and their expression-result/scoping semantics.
        Node localTopic = new OperatorNode("local", dollarUnderscore, index);
        statements.addFirst(new BinaryOperatorNode("=", localTopic, condition, index));
        return givenBlock;
    }

    /** A non-declaration scalar assignment is a Perl topicalizer lvalue. */
    private static boolean usesAssignableGivenTopic(Node condition) {
        if (!(condition instanceof BinaryOperatorNode assignment) || !assignment.operator.equals("=")) {
            return false;
        }
        if (assignment.left instanceof OperatorNode declaration
                && (declaration.operator.equals("my") || declaration.operator.equals("our")
                || declaration.operator.equals("state"))) {
            return false;
        }
        return LValueVisitor.getContext(assignment.left) == RuntimeContextType.SCALAR;
    }

    /**
     * Returns true if the given AST node is a syntactically empty list — that is,
     * a ListNode whose elements are themselves all syntactically empty lists
     * (or which has no elements at all). Examples that match: `()`, `qw()`,
     * `((), qw())`. Examples that do not match: `@list`, `(1)`, `qw(a)`.
     *
     * Used by `use` parsing to detect `use Foo qw()` and similar forms, which
     * Perl treats as "skip import" — distinct from `use Foo` (no list at all,
     * imports defaults) and `use Foo @empty` (calls import even if @empty is
     * runtime-empty).
     */
    private static boolean isStaticallyEmptyList(Node node) {
        if (!(node instanceof ListNode listNode)) {
            return false;
        }
        for (Node child : listNode.elements) {
            if (!isStaticallyEmptyList(child)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses a use or no declaration.
     *
     * @param parser The Parser instance
     * @param token  The current token
     * @return A ListNode representing the use/no declaration
     */
    public static Node parseUseDeclaration(Parser parser, LexerToken token) {
        EmitterContext ctx = parser.ctx;
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("use: " + token.text);
        boolean isNoDeclaration = token.text.equals("no");

        // Capture token index for caller() before consuming any tokens
        int useTokenIndex = parser.tokenIndex;
        String usePackage = ctx.symbolTable.getCurrentPackage();
        boolean usePackageIsClass = ctx.symbolTable.currentPackageIsClass();
        GlobalVariable.getGlobalIO(usePackage + "::BEGIN");
        
        TokenUtils.consume(parser);   // "use"
        token = TokenUtils.peek(parser);

        String fullName = null;
        String packageName = null;
        if (token.type != LexerTokenType.NUMBER && !token.text.matches("^v\\d+")) {
            if (token.type != LexerTokenType.IDENTIFIER) {
                // Not a valid module name token
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
            }
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("use module: " + token);
            packageName = IdentifierParser.parseSubroutineIdentifier(parser, true);
            if (packageName == null) {
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
            }
            fullName = NameNormalizer.moduleToFilename(packageName);
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("use fullName: " + fullName);
        }

        // Parse Version string
        int currentIndex = parser.tokenIndex;
        RuntimeScalar versionScalar = scalarUndef;
        // `use v5.40` is a Perl language-version declaration, not a module
        // version requirement.  Its v-string retains its normal expression
        // semantics; package and module versions preserve source spelling.
        Node versionNode = parseOptionalPackageVersion(parser, packageName == null);
        if (versionNode != null) {
            if (TokenUtils.peek(parser).text.equals(",")) {
                // no comma allowed after version
                versionNode = null;
                parser.tokenIndex = currentIndex; // backtrack
            }
        }
        if (versionNode != null) {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("use version: " + versionNode + " next:" + TokenUtils.peek(parser));
            // Extract version string using ExtractValueVisitor
            RuntimeList versionValues = ExtractValueVisitor.getValues(versionNode);
            if (!versionValues.isEmpty()) {
                // String versionString = versionValues.elements.getFirst().toString();
                // parser.ctx.logDebug("use version String: " + printable(versionString));
                versionScalar = versionValues.getFirst();
                if (packageName == null) {
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("use version: check Perl version");
                    if (isNoDeclaration) {
                        // "no VERSION" fails if current Perl >= VERSION
                        VersionHelper.compareVersionNoDeclaration(
                                Configuration.getPerlVersionVString(),
                                versionScalar);
                    } else {
                        // "use VERSION" fails if current Perl < VERSION
                        VersionHelper.compareVersion(
                                Configuration.getPerlVersionVString(),
                                versionScalar,
                                "Perl");
                        rejectRepeatedUseVersion(parser, versionScalar);
                    }

                    if (!isNoDeclaration) {
                        // Enable/disable features based on Perl version (only for "use", not "no")
                        setCurrentScope(parser.ctx.symbolTable);
                        // ":5.34"
                        String[] parts = normalizeVersion(versionScalar).split("\\.");
                        int majorVersion = Integer.parseInt(parts[0]);
                        int minorVersion = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;

                        // If the minor version is odd, increment it to make it the next even version
                        if (minorVersion % 2 != 0) {
                            minorVersion++;
                        }

                        String closestVersion = minorVersion < 10
                                ? ":default"
                                : ":" + majorVersion + "." + minorVersion;
                        org.perlonjava.runtime.perlmodule.Feature.getFeatureManager().enableFeatureBundle(closestVersion);
                        if (majorVersion == 5 && minorVersion >= 40) {
                            org.perlonjava.runtime.perlmodule.Builtin.importV540Lexically(
                                    parser.ctx.symbolTable);
                        }

                        if (minorVersion >= 12) {
                            // If the specified Perl version is 5.12 or higher,
                            // strictures are enabled lexically.
                            parser.ctx.symbolTable.enableStrictOptionUnlessExplicit(
                                    org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_REFS
                                            | org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_SUBS
                                            | org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_VARS);
                        }
                        if (minorVersion >= 35) {
                            // If the specified Perl version is 5.35.0 or higher,
                            // warnings are enabled.
                            useWarnings(new RuntimeArray(
                                    new RuntimeScalar("warnings"),
                                    new RuntimeScalar("all")), RuntimeContextType.VOID);
                            // Copy warning flags to ALL levels of the parser's symbol table
                            // This matches what's done after import() for 'use warnings'
                            java.util.BitSet currentWarnings = getCurrentScope().warningFlagsStack.peek();
                            for (int i = 0; i < parser.ctx.symbolTable.warningFlagsStack.size(); i++) {
                                parser.ctx.symbolTable.warningFlagsStack.set(i, (java.util.BitSet) currentWarnings.clone());
                            }
                            parser.ctx.symbolTable.invalidateWarningBitsCache();
                        }
                    }
                }
            }
            if (packageName == null) {
                // `use` statement can terminate after Version.
                // Do not early-return here; we still want to consume an optional statement terminator
                // and return a CompilerFlagNode so lexical flag changes are applied during codegen.
            }
        }

        // Parse the parameter list.
        // Real Perl wraps the use's arg list in an implicit BEGIN block, so
        // `our` declarations inside `use if (not our $x), 'M'` get their own
        // lexical scope and do not collide with the surrounding script's
        // `our` declarations. Mirror that by entering a new symbol-table
        // scope for the parse, otherwise repeated patterns like
        //   use if (not our $__mx_is_compiled), 'Moose::Meta::Class';
        //   use if (not our $__mx_is_compiled), metaclass => 'Moose::Meta::Class';
        // (idiomatic in Moose/Object.pm) emit spurious "our variable
        // redeclared" warnings.
        boolean startsParenthesizedList = TokenUtils.peek(parser).text.equals("(");
        int listStartIndex = parser.tokenIndex;
        int useArgScope = parser.ctx.symbolTable.enterScope();
        Node list;
        try {
            list = ListParser.parseZeroOrMoreList(parser, 0, false, false, false, false);
        } finally {
            parser.ctx.symbolTable.exitScope(useArgScope);
        }
        // Perl skips import for a syntactically empty list such as `use Foo ()`
        // or `use Foo qw()`. A bare `use Foo` also has an empty AST, but has no
        // list syntax and must call import() to request default exports. An
        // evaluated expression that happens to return no values is not empty
        // syntax and must still call import().
        boolean hasEmptyLiteralList = isStaticallyEmptyList(list)
                && (startsParenthesizedList || parser.tokenIndex > listStartIndex);
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Use statement list startsParenthesized:" + startsParenthesizedList + " ast:" + list);

        StatementResolver.parseStatementTerminator(parser);

        boolean requireOverrideInstalled = GlobalVariable.isGlobalCodeRefDefined("CORE::GLOBAL::require");
        if (parser.parsingEvalString && requireOverrideInstalled && fullName == null && versionNode != null) {
            RuntimeArray requireArgs = new RuntimeArray();
            RuntimeArray.push(requireArgs, versionScalar);
            RuntimeCode.apply(GlobalVariable.getGlobalCodeRefForFreshLookup("CORE::GLOBAL::require"),
                    requireArgs, RuntimeContextType.VOID);
        }

        if (fullName != null) {
            // execute the statement immediately, using:
            // `require "fullName.pm"`

            ScopedSymbolTable.FastStack<Integer> savedRequireStrict =
                    cloneIntegerStack(ctx.symbolTable.strictOptionsStack);
            ScopedSymbolTable.FastStack<Integer> savedRequireFeatures =
                    cloneIntegerStack(ctx.symbolTable.featureFlagsStack);
            ScopedSymbolTable.FastStack<BitSet> savedRequireWarnings =
                    cloneBitSetStack(ctx.symbolTable.warningFlagsStack);
            ScopedSymbolTable.FastStack<BitSet> savedRequireFatalWarnings =
                    cloneBitSetStack(ctx.symbolTable.warningFatalStack);
            ScopedSymbolTable.FastStack<BitSet> savedRequireDisabledWarnings =
                    cloneBitSetStack(ctx.symbolTable.warningDisabledStack);

            // Setup the caller stack - use getSourceLocationAccurate to honor #line directives
            ErrorMessageUtil.SourceLocation loc = ctx.errorUtil.getSourceLocationAccurate(useTokenIndex);
            CallerStack.push(
                    ctx.symbolTable.getCurrentPackage(),
                    loc.fileName(),
                    loc.lineNumber());
            try {

                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Use statement: " + fullName + " called from " + CallerStack.peek(0));

                // execute 'require(fullName)'
                RuntimeScalar ret;
                try {
                    if (requireOverrideInstalled) {
                        RuntimeArray requireArgs = new RuntimeArray();
                        RuntimeArray.push(requireArgs, new RuntimeScalar(fullName));
                        RuntimeList result = RuntimeCode.apply(
                                GlobalVariable.getGlobalCodeRefForFreshLookup("CORE::GLOBAL::require"),
                                requireArgs, RuntimeContextType.SCALAR);
                        ret = result.isEmpty() ? scalarUndef : result.getFirst();
                    } else {
                        ret = ModuleOperators.require(new RuntimeScalar(fullName));
                    }
                } finally {
                    restoreStack(ctx.symbolTable.strictOptionsStack, savedRequireStrict);
                    restoreStack(ctx.symbolTable.featureFlagsStack, savedRequireFeatures);
                    restoreStack(ctx.symbolTable.warningFlagsStack, savedRequireWarnings);
                    restoreStack(ctx.symbolTable.warningFatalStack, savedRequireFatalWarnings);
                    restoreStack(ctx.symbolTable.warningDisabledStack, savedRequireDisabledWarnings);
                }
                // A module loaded by `use` may invoke re->import while its
                // own compilation unit is active. That pragma is lexical to
                // the surrounding use site; transfer only re's public state,
                // never the module's strict/warnings/features.
                ScopedSymbolTable loadedScope = ModuleOperators.takeLastLoadedScope();
                if (loadedScope != null) {
                    parser.ctx.symbolTable.copyLexicalRegexPragmaFrom(loadedScope);
                }
                SpecialBlockParser.setCurrentScope(parser.ctx.symbolTable);
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Use statement return: " + ret);

                if (versionNode != null) {
                    // check module version via method dispatch (Module->VERSION(version))
                    // This must go through normal method resolution so that custom VERSION
                    // methods (e.g., sub tests::VERSION { ... }) are called.
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("use version: check module version");

                    // Look up the VERSION method via can()
                    RuntimeArray canArgs = new RuntimeArray();
                    RuntimeArray.push(canArgs, new RuntimeScalar(packageName));
                    RuntimeArray.push(canArgs, new RuntimeScalar("VERSION"));
                    RuntimeList codeList = Universal.can(canArgs, RuntimeContextType.SCALAR);

                    if (codeList.size() == 1) {
                        RuntimeScalar code = codeList.getFirst();
                        if (code.getBoolean()) {
                            // Call the VERSION method: Module->VERSION(version)
                            RuntimeArray versionArgs = new RuntimeArray();
                            RuntimeArray.push(versionArgs, new RuntimeScalar(packageName));
                            RuntimeArray.push(versionArgs, versionScalar);
                            RuntimeCode.apply(code, versionArgs, RuntimeContextType.SCALAR);
                        } else {
                            // No VERSION method found, fall back to Universal.VERSION
                            RuntimeArray versionArgs = new RuntimeArray();
                            RuntimeArray.push(versionArgs, new RuntimeScalar(packageName));
                            RuntimeArray.push(versionArgs, versionScalar);
                            Universal.VERSION(versionArgs, RuntimeContextType.SCALAR);
                        }
                    } else {
                        // can() returned unexpected result, fall back to Universal.VERSION
                        RuntimeArray versionArgs = new RuntimeArray();
                        RuntimeArray.push(versionArgs, new RuntimeScalar(packageName));
                        RuntimeArray.push(versionArgs, versionScalar);
                        Universal.VERSION(versionArgs, RuntimeContextType.SCALAR);
                    }
                }

                // call Module->import( LIST )
                // or Module->unimport( LIST )

                // Before executing the argument list, process any pending heredocs.
                // This handles cases like: use constant FOO => <<'EOT'; ... \n heredoc content \n EOT
                // The heredoc content comes after the newline that follows the ';', but the
                // BEGIN-equivalent evaluation of the import list happens immediately, so we
                // must fill in heredoc bodies before the list is compiled and executed.
                if (!parser.getHeredocNodes().isEmpty()) {
                    int savedIndex = parser.tokenIndex;
                    int newlineIndex = -1;
                    for (int i = savedIndex; i < parser.tokens.size(); i++) {
                        if (parser.tokens.get(i).type == LexerTokenType.NEWLINE) {
                            newlineIndex = i;
                            break;
                        }
                    }
                    if (newlineIndex >= 0) {
                        parser.tokenIndex = newlineIndex;
                        ParseHeredoc.parseHeredocAfterNewline(parser);
                        parser.heredocSkipToIndex = parser.tokenIndex;
                        parser.heredocNewlineIndex = newlineIndex;
                        parser.tokenIndex = savedIndex;
                    }
                }

                // Execute the argument list immediately in LIST context.
                // This is necessary for expressions like: use lib ($path =~ /^(.*)$/);
                // where the regex match must return captured groups, not just success/failure.
                //
                // The synthetic BEGIN wrapper used for list evaluation has its own compiler
                // context. Its final lexical pragma state must not be copied back over the
                // surrounding file scope; the actual pragma effect of a `use` statement happens
                // below when import()/unimport() is invoked against parser.ctx.symbolTable.
                ScopedSymbolTable.FastStack<BitSet> savedWarningFlagsStack = cloneBitSetStack(ctx.symbolTable.warningFlagsStack);
                ScopedSymbolTable.FastStack<BitSet> savedWarningFatalStack = cloneBitSetStack(ctx.symbolTable.warningFatalStack);
                ScopedSymbolTable.FastStack<BitSet> savedWarningDisabledStack = cloneBitSetStack(ctx.symbolTable.warningDisabledStack);
                ScopedSymbolTable.FastStack<Integer> savedFeatureFlagsStack = cloneIntegerStack(ctx.symbolTable.featureFlagsStack);
                ScopedSymbolTable.FastStack<Integer> savedStrictOptionsStack = cloneIntegerStack(ctx.symbolTable.strictOptionsStack);
                RuntimeList args;
                try {
                    // The implicit BEGIN wrapper that evaluates a use/no
                    // argument list is compiler infrastructure.  Its code is
                    // not an executable source statement, so under -d it must
                    // not produce a DB::DB callback before the import itself.
                    if (list instanceof AbstractNode listNode) {
                        listNode.setAnnotation("skipDebug", true);
                        listNode.setAnnotation("skipSpecialBlockInvokeDebug", true);
                    }
                    args = runSpecialBlock(parser, "BEGIN", list, RuntimeContextType.LIST);
                } finally {
                    restoreStack(ctx.symbolTable.warningFlagsStack, savedWarningFlagsStack);
                    restoreStack(ctx.symbolTable.warningFatalStack, savedWarningFatalStack);
                    restoreStack(ctx.symbolTable.warningDisabledStack, savedWarningDisabledStack);
                    restoreStack(ctx.symbolTable.featureFlagsStack, savedFeatureFlagsStack);
                    restoreStack(ctx.symbolTable.strictOptionsStack, savedStrictOptionsStack);
                }

                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Use statement list: " + args);
                if (hasEmptyLiteralList && args.isEmpty()) {
                    // do not import
                } else {
                    // fetch the method using `can` operator
                    String importMethod = isNoDeclaration ? "unimport" : "import";
                    RuntimeArray canArgs = new RuntimeArray();
                    RuntimeArray.push(canArgs, new RuntimeScalar(packageName));
                    RuntimeArray.push(canArgs, new RuntimeScalar(importMethod));

                    RuntimeList codeList = null;
                    boolean previousAutoloadEnabled = InheritanceResolver.isAutoloadEnabled();
                    InheritanceResolver.setAutoloadEnabled(false);
                    try {
                        codeList = Universal.can(canArgs, RuntimeContextType.SCALAR);
                    } finally {
                        InheritanceResolver.setAutoloadEnabled(previousAutoloadEnabled);
                    }

                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Use can(" + packageName + ", " + importMethod + "): " + codeList);
                    if (codeList.size() == 1) {
                        RuntimeScalar code = codeList.getFirst();
                        if (code.getBoolean()) {
                            if (importMethod.equals("import")
                                    && !GlobalVariable.existsGlobalCodeRef(packageName + "::import")
                                    && code.value instanceof RuntimeCode importedCode
                                    && importedCode.packageName != null
                                    && !importedCode.packageName.isEmpty()
                                    && !importedCode.packageName.equals(packageName)) {
                                GlobalVariable.recordInheritedStashCodeAlias(
                                        packageName + "::import",
                                        importedCode.packageName + "::import");
                            }
                            // call the method
                            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Use call : " + importMethod + "(" + args + ")");
                            RuntimeArray importArgs = args.getArrayOfAlias();
                            RuntimeArray.unshift(importArgs, new RuntimeScalar(packageName));
                            setCurrentScope(parser.ctx.symbolTable);
                            // `use Module` executes at compile time, but under
                            // -d it is still an ordinary Perl subroutine entry
                            // and must be visible to DB::sub.
                            SpecialBlockParser.pushCompileTimePragmaMutationScope(
                                    parser.ctx.symbolTable);
                            try {
                                RuntimeList res = DebugHooks.dispatchSubroutine(
                                        code, importArgs, RuntimeContextType.SCALAR);
                                if (res == null) {
                                    res = RuntimeCode.apply(code, importArgs, RuntimeContextType.SCALAR);
                                }

                                // Handle TAILCALL with trampoline loop (for goto &sub in import methods)
                                // This is needed for Moo::Role which does: goto &Role::Tiny::import
                                while (res.isNonLocalGoto()) {
                                    RuntimeControlFlowList flow = (RuntimeControlFlowList) res;
                                    if (flow.getControlFlowType() == ControlFlowType.TAILCALL) {
                                        RuntimeScalar codeRef = flow.getTailCallCodeRef();
                                        RuntimeArray callArgs = flow.getTailCallArgs();
                                        res = RuntimeCode.apply(codeRef, "tailcall", callArgs, RuntimeContextType.SCALAR);
                                    } else {
                                        break;
                                    }
                                }
                            } finally {
                                SpecialBlockParser.popCompileTimePragmaMutationScope();
                            }

                            // overloading.pm stores HINT_NO_AMAGIC in $^H. Its
                            // pure-Perl import method executes in a synthetic
                            // BEGIN wrapper, so apply the public hint directly
                            // to the enclosing compiler scope as Perl does.
                            if ("overloading".equals(packageName)) {
                                if (isNoDeclaration) {
                                    parser.ctx.symbolTable.enableStrictOption(Strict.HINT_NO_AMAGIC);
                                } else {
                                    parser.ctx.symbolTable.disableStrictOption(Strict.HINT_NO_AMAGIC);
                                }
                            }

                            // Source decoding after use/no utf8 belongs to the
                            // enclosing parser scope. An interpreter-backed
                            // synthetic import frame restores its own pragma
                            // state on return, so retain the public hint here.
                            if ("utf8".equals(packageName)) {
                                if (isNoDeclaration) {
                                    parser.ctx.symbolTable.disableStrictOption(Strict.HINT_UTF8);
                                } else {
                                    parser.ctx.symbolTable.enableStrictOption(Strict.HINT_UTF8);
                                }
                            }

                            // builtin exports are lexical, rather than package
                            // globals.  In particular, `use builtin 'weaken'`
                            // must still resolve after a later `package` statement.
                            if (!isNoDeclaration && "builtin".equals(packageName)) {
                                org.perlonjava.runtime.perlmodule.Builtin.importLexically(
                                        parser.ctx.symbolTable, args);
                            }

                            // Check if a source filter was installed during import()
                            // If so, we need to rejoin remaining tokens, apply the filter, and re-tokenize
                            if (FilterUtilCall.wasFilterInstalled()) {
                                applySourceFilterToRemainingTokens(parser);
                            }

                            ParserExtensionRegistry.applyModulePragma(
                                    parser, packageName, !isNoDeclaration, args);
                        }
                    }
                }
            } finally {
                // restore the caller stack
                CallerStack.pop();
            }
        }

        // Imports may compile nested evals and load modules while this source
        // is still being parsed. Their package declarations are scoped to
        // those compilations and must not replace the use site's package.
        ctx.symbolTable.setCurrentPackage(usePackage, usePackageIsClass);
        // Get warning scope ID if "no warnings" was called (for runtime propagation)
        int warningScopeId = getLastScopeId();
        clearLastScopeId();
        java.util.Set<String> disabledWarningCategories =
                ctx.symbolTable.getDisabledWarningCategories();
        if (warningScopeId == 0 && !disabledWarningCategories.isEmpty()) {
            // An import method can consume the nested BEGIN wrapper's scope ID
            // while leaving its lexical warning mask on the importing file.
            warningScopeId = org.perlonjava.runtime.runtimetypes.WarningFlags
                    .registerScopeWarnings(disabledWarningCategories);
            clearLastScopeId();
        }
        if (warningScopeId > 0) {
            parser.parsedLocal = true;
        }

        // return the current compiler flags
        // If warningScopeId > 0, this node needs to emit runtime code for local ${^WARNING_SCOPE}
        java.util.BitSet fatalFlags = (java.util.BitSet) ctx.symbolTable.warningFatalStack.peek().clone();
        java.util.BitSet disabledFlags = (java.util.BitSet) ctx.symbolTable.warningDisabledStack.peek().clone();
        // Snapshot compile-time %^H for caller()[10] support
        int hintHashSnapshotId = HintHashRegistry.snapshotCurrentHintHash();
        CompilerFlagNode result = new CompilerFlagNode(
                (java.util.BitSet) ctx.symbolTable.warningFlagsStack.peek().clone(),
                fatalFlags,
                disabledFlags,
                ctx.symbolTable.featureFlagsStack.peek(),
                SpecialBlockParser.runtimeStrictOptions(
                        ctx.symbolTable, parser.parsingEvalString),
                warningScopeId,
                hintHashSnapshotId,
                parser.tokenIndex);
        // Only mark as compileTimeOnly if no runtime code is needed
        if (warningScopeId == 0 && hintHashSnapshotId == 0) {
            result.setAnnotation("compileTimeOnly", true);
        }
        return result;
    }

    private static void rejectRepeatedUseVersion(Parser parser, RuntimeScalar version) {
        String requested = normalizeVersion(version);
        ScopedSymbolTable symbolTable = parser.ctx.symbolTable;
        String previous = symbolTable.getUseVersion();
        if (previous != null) {
            // Before v5.10, use VERSION only selected the minimum interpreter
            // version and had no lexical feature or strictness side effects.
            // Blead therefore permits one later declaration after such a
            // legacy minimum. Repeating the current version is always valid.
            if (versionAtLeast(previous, 5, 10) && !previous.equals(requested)) {
                String message;
                if (versionAtLeast(requested, 5, 39)) {
                    message = "use VERSION of 5.39 or above is not permitted while another use VERSION is in scope";
                } else if (versionAtLeast(previous, 5, 39)) {
                    message = "use VERSION is not permitted while another use VERSION of 5.39 or above is in scope";
                } else if (versionAtLeast(previous, 5, 11) && !versionAtLeast(requested, 5, 11)) {
                    message = "Downgrading a use VERSION declaration to below v5.11 is not permitted";
                } else {
                    message = "Changing use VERSION while another use VERSION is in scope is not permitted";
                }
                var loc = parser.ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
                throw new PerlParserException(message + " at " + loc.fileName() + " line " + loc.lineNumber() + ".");
            }
        }
        symbolTable.setUseVersion(requested);
    }

    /**
     * Creates a prologue flag node for an anonymous callback block.  Such a
     * block is a subroutine compiled at its lexical definition site, so its
     * body needs the definition site's hint snapshot when it later runs from
     * a helper such as Test2::API::intercept.
     */
    static CompilerFlagNode callbackDefinitionFlags(Parser parser, int hintHashSnapshotId) {
        if (hintHashSnapshotId == 0) return null;
        ScopedSymbolTable symbols = parser.ctx.symbolTable;
        java.util.BitSet fatalFlags = (java.util.BitSet) symbols.warningFatalStack.peek().clone();
        java.util.BitSet disabledFlags = (java.util.BitSet) symbols.warningDisabledStack.peek().clone();
        return new CompilerFlagNode(
                (java.util.BitSet) symbols.warningFlagsStack.peek().clone(),
                fatalFlags,
                disabledFlags,
                symbols.featureFlagsStack.peek(),
                SpecialBlockParser.runtimeStrictOptions(symbols, parser.parsingEvalString),
                0,
                hintHashSnapshotId,
                parser.tokenIndex);
    }

    private static boolean versionAtLeast(String version, int major, int minor) {
        String[] parts = version.split("\\.");
        int actualMajor = Integer.parseInt(parts[0]);
        int actualMinor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        return actualMajor > major || (actualMajor == major && actualMinor >= minor);
    }

    /**
     * Parses a package declaration.
     *
     * @param parser The Parser instance
     * @param token  The current token
     * @return An OperatorNode or BlockNode representing the package declaration
     */
    public static Node parsePackageDeclaration(Parser parser, LexerToken token) {
        TokenUtils.consume(parser);
        String packageName = IdentifierParser.parseSubroutineIdentifier(parser);
        if (packageName == null) {
            throw new PerlCompilerException(parser.tokenIndex, "Syntax error", parser.ctx.errorUtil);
        }
        // __PACKAGE__ is the stash's name, fixed by the spelling that created it.
        packageName = NameNormalizer.stashName(packageName);

        // Remember that this package exists
        packageExistsCache.put(packageName, true);
        GlobalVariable.ensurePackageStash(packageName);

        boolean isClass = token.text.equals("class") || token.text.equals("role");

        // Emit experimental warning for 'class' if warnings are enabled
        if (isClass && parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::class")) {
            try {
                WarnDie.warn(
                        new RuntimeScalar("class is experimental"),
                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(parser.tokenIndex))
                );
            } catch (Exception e) {
                // If warning system isn't initialized yet, fall back to System.err
                System.err.println("class is experimental" + parser.ctx.errorUtil.warningLocation(parser.tokenIndex) + ".");
            }
        }

        IdentifierNode nameNode = new IdentifierNode(packageName, parser.tokenIndex);
        // Roles share Object::Pad's class-body lowering and package dispatch;
        // retain the existing class operator for both execution backends.
        OperatorNode packageNode = new OperatorNode(token.text.equals("role") ? "class" : token.text,
                nameNode, parser.tokenIndex);
        packageNode.setAnnotation("isClass", isClass);
        packageNode.setAnnotation("isRole", token.text.equals("role"));

        // Register this as a Perl 5.38+ class for proper stringification
        if (isClass) {
            if (GlobalVariable.existsGlobalArray(packageName + "::ISA")
                    && !GlobalVariable.getGlobalArray(packageName + "::ISA").elements.isEmpty()) {
                throw PerlCompilerException.withSourceLocation(parser.tokenIndex,
                        "Cannot create class " + packageName + " as it already has a non-empty @ISA",
                        parser.ctx.errorUtil);
            }
            if (ClassRegistry.isClass(packageName)) {
                // An eval may catch an incomplete class body's parse error before
                // this declaration parser can roll back the provisional registry
                // entry. Such a class never finished method registration, so it
                // has no constructor and may be replaced by a complete class.
                if (GlobalVariable.existsGlobalCodeRef(packageName + "::new")) {
                    throw PerlCompilerException.withSourceLocation(parser.tokenIndex,
                            "Cannot reopen existing class \"" + packageName + "\"", parser.ctx.errorUtil);
                }
                ClassRegistry.unregisterClass(packageName);
            }
            ClassRegistry.registerClass(packageName);
        }

        // Parse Version string and store it in the symbol table
        validatePackageVersion(parser);
        Node version = parseOptionalPackageVersion(parser, false);
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("package version: " + version);
        if (version != null) {
            // Extract the actual version value from the node
            String versionString = null;
            if (version instanceof NumberNode) {
                versionString = ((NumberNode) version).value;
            } else if (version instanceof StringNode) {
                versionString = ((StringNode) version).value;
            }
            // Store the version in the symbol table for this package
            if (versionString != null) {
                // NumberNode retains source precision globally, but package
                // version scalars use normal numeric stringification.
                if (!versionString.startsWith("v") && versionString.contains(".")) {
                    versionString = versionString.replaceFirst("\\.?0+$", "");
                    if (versionString.isEmpty()) {
                        versionString = "0";
                    }
                }
                parser.ctx.symbolTable.setPackageVersion(packageName, versionString);
            }
        }

        // Parse class attributes (e.g., :isa(ParentClass))
        if (isClass) {
            parseClassAttributes(parser, packageNode, packageName);
        }

        BlockNode block;
        try {
            block = parseOptionalPackageBlock(parser, nameNode, packageNode);
        } catch (PerlCompilerException error) {
            // A class must be visible while its body is parsed so direct method
            // calls receive class semantics.  Do not leave that provisional
            // registration behind if an incomplete class body fails to parse.
            if (isClass) {
                ClassRegistry.unregisterClass(packageName);
            }
            throw error;
        }
        if (block != null) return block;

        StatementResolver.parseStatementTerminator(parser);
        parser.ctx.symbolTable.setCurrentPackage(nameNode.name, isClass);

        // For unit class syntax (class Name;), we need to generate a minimal class
        // with just a constructor, even though there's no block
        if (isClass) {
            // Create an empty block for the class
            BlockNode emptyBlock = new BlockNode(new ArrayList<>(), parser.tokenIndex);
            emptyBlock.setAnnotation("unitClassDeclaration", Boolean.TRUE);
            emptyBlock.elements.add(packageNode);

            // Transform it to generate constructor
            emptyBlock = ClassTransformer.transformClassBlock(emptyBlock, nameNode.name, parser);

            // Register deferred methods (constructor and any accessors)
            // Same logic as in parseOptionalPackageBlock

            // Register user-defined methods (none for unit class)
            @SuppressWarnings("unchecked")
            List<SubroutineNode> deferredMethods = (List<SubroutineNode>) emptyBlock.getAnnotation("deferredMethods");
            if (deferredMethods != null) {
                for (SubroutineNode method : deferredMethods) {
                    SubroutineParser.handleNamedSubWithFilter(parser, method.name, method.prototype,
                            method.attributes, (BlockNode) method.block, false, "method");
                }
            }

            // Register generated methods (constructor and accessors)
            SubroutineNode deferredConstructor = (SubroutineNode) emptyBlock.getAnnotation("deferredConstructor");
            if (deferredConstructor != null) {
                SubroutineParser.handleNamedSubWithFilter(parser, deferredConstructor.name, deferredConstructor.prototype,
                        deferredConstructor.attributes, (BlockNode) deferredConstructor.block, true, null);
            }

            @SuppressWarnings("unchecked")
            List<SubroutineNode> deferredAccessors = (List<SubroutineNode>) emptyBlock.getAnnotation("deferredAccessors");
            if (deferredAccessors != null) {
                for (SubroutineNode accessor : deferredAccessors) {
                    SubroutineParser.handleNamedSubWithFilter(parser, accessor.name, accessor.prototype,
                            accessor.attributes, (BlockNode) accessor.block, true, null);
                }
            }

            return emptyBlock;
        }

        // Mark package declarations as not producing a return value.
        // In Perl 5, `package Foo;` is transparent for block return values:
        // `eval "42; package Foo;"` returns 42, not empty string.
        packageNode.setAnnotation("noReturnValue", true);
        return packageNode;
    }

    /**
     * Parses class attributes like :isa(ParentClass)
     *
     * @param parser      The Parser instance
     * @param packageNode The OperatorNode representing the class declaration
     */
    private static void parseClassAttributes(Parser parser, OperatorNode packageNode, String className) {
        LexerToken token = TokenUtils.peek(parser);

        while (token.text.equals(":")) {
            TokenUtils.consume(parser); // consume ':'
            token = TokenUtils.peek(parser);

            if (token.text.equals("isa")) {
                TokenUtils.consume(parser); // consume 'isa'

                // Expect opening parenthesis
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");

                // Parse parent class name
                token = TokenUtils.peek(parser);
                if (token.type != LexerTokenType.IDENTIFIER) {
                    throw new PerlCompilerException(parser.tokenIndex,
                            "Expected class name after :isa(", parser.ctx.errorUtil);
                }

                String parentClass = TokenUtils.consume(parser).text;

                // Handle qualified class names (e.g., Parent::Class)
                while (TokenUtils.peek(parser).text.equals("::")) {
                    TokenUtils.consume(parser); // consume '::'
                    token = TokenUtils.peek(parser);
                    if (token.type != LexerTokenType.IDENTIFIER) {
                        throw new PerlCompilerException(parser.tokenIndex,
                                "Expected identifier after '::'", parser.ctx.errorUtil);
                    }
                    parentClass += "::" + TokenUtils.consume(parser).text;
                }

                // Store parent class in annotations
                packageNode.setAnnotation("parentClass", parentClass);

                // A class declared as a nested package loads its enclosing
                // class before validating :isa.  Perl does this while loading
                // `A/B.pm` for `class A::B :isa(A)`, so A need not have been
                // explicitly used by the child module.
                if (!ClassRegistry.isClass(parentClass)
                        && className.startsWith(parentClass + "::")) {
                    ModuleOperators.require(new RuntimeScalar(
                            NameNormalizer.moduleToFilename(parentClass)));
                }

                if (!ClassRegistry.isClass(parentClass)) {
                    throw PerlCompilerException.withSourceLocation(packageNode.getIndex(),
                            "Class :isa attribute requires a class but \"" + parentClass + "\" is not one",
                            parser.ctx.errorUtil);
                }

                // Register in FieldRegistry for field inheritance tracking
                // We'll register this after we know the class name

                // Handle optional version number using the existing version parser
                // This properly handles v-strings, floating point versions, etc.
                Node versionNode = parseOptionalPackageVersion(parser, false);
                if (versionNode != null) {
                    // System.err.println("DEBUG: :isa() has version requirement");
                    // Store version node for version checking
                    packageNode.setAnnotation("parentVersion", versionNode);

                    // Use the same approach as parseUseDeclaration for version checking
                    // Extract version value using ExtractValueVisitor
                    RuntimeList versionValues = ExtractValueVisitor.getValues(versionNode);
                    // System.err.println("DEBUG: ExtractValueVisitor returned " + versionValues.size() + " values");
                    if (!versionValues.isEmpty()) {
                        RuntimeScalar requiredVersion = versionValues.getFirst();
                        // System.err.println("DEBUG: Required version for " + parentClass + ": " + requiredVersion);

                        // Get the actual version of the parent class from the symbol table
                        String parentVersionStr = parser.ctx.symbolTable.getPackageVersion(parentClass);
                        // System.err.println("DEBUG: Parent " + parentClass + " version from symbol table: " + parentVersionStr);
                        if (parentVersionStr != null) {
                            // Use VersionHelper.compareVersion for consistent version checking
                            // This handles v-strings, underscores, and all version formats properly
                            RuntimeScalar parentVersion = new RuntimeScalar(parentVersionStr);

                            // System.err.println("DEBUG: Comparing versions - has: " + parentVersion + ", wants: " + requiredVersion);
                            // This will throw the appropriate exception if version is insufficient
                            VersionHelper.compareVersion(parentVersion, requiredVersion, parentClass);
                            // System.err.println("DEBUG: Version check passed!");
                        } else {
                            // System.err.println("DEBUG: No version found for parent class " + parentClass);
                        }
                    } else {
                        // System.err.println("DEBUG: ExtractValueVisitor returned empty list");
                    }
                } else {
                    // System.err.println("DEBUG: :isa() has no version requirement for " + parentClass);
                }

                // Expect closing parenthesis
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
            } else if (token.text.equals("repr") || token.text.equals("compat")
                    || token.text.equals("Struct") || token.text.equals("strict")) {
                String attribute = TokenUtils.consume(parser).text;
                String attributeValue = "";
                if (TokenUtils.peek(parser).text.equals("(")) {
                    TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
                    LexerToken value = TokenUtils.peek(parser);
                    if (value.type != LexerTokenType.IDENTIFIER) {
                        throw new PerlCompilerException(parser.tokenIndex,
                                "Expected value for :" + attribute + " attribute", parser.ctx.errorUtil);
                    }
                    attributeValue = TokenUtils.consume(parser).text;
                    TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
                }
                if (attribute.equals("repr")
                        && !attributeValue.equals("HASH") && !attributeValue.equals("keys")) {
                    throw PerlCompilerException.withSourceLocation(packageNode.getIndex(),
                            "PerlOnJava supports only Object::Pad :repr(HASH) and :repr(keys)",
                            parser.ctx.errorUtil);
                }
                if (attribute.equals("repr")) {
                    packageNode.setAnnotation("repr", attributeValue);
                    FieldRegistry.setHashRepresentation(className, "HASH".equals(attributeValue));
                    FieldRegistry.setKeyRepresentation(className, "keys".equals(attributeValue));
                }
                if (attribute.equals("compat") && !attributeValue.equals("invokable")) {
                    throw PerlCompilerException.withSourceLocation(packageNode.getIndex(),
                            "Unsupported Object::Pad compatibility mode: " + attributeValue,
                            parser.ctx.errorUtil);
                }
                if (attribute.equals("Struct")) {
                    if (!attributeValue.isEmpty() && !attributeValue.equals("readonly")) {
                        throw PerlCompilerException.withSourceLocation(packageNode.getIndex(),
                                "Unsupported Object::Pad Struct mode: " + attributeValue,
                                parser.ctx.errorUtil);
                    }
                    packageNode.setAnnotation("struct", Boolean.TRUE);
                    packageNode.setAnnotation("structReadonly", attributeValue.equals("readonly"));
                }
                if (attribute.equals("strict")) {
                    if (!attributeValue.equals("params")) {
                        throw PerlCompilerException.withSourceLocation(packageNode.getIndex(),
                                "Unsupported Object::Pad strict mode: " + attributeValue,
                                parser.ctx.errorUtil);
                    }
                    packageNode.setAnnotation("strictParams", Boolean.TRUE);
                }
            } else if (token.text.equals("does")) {
                TokenUtils.consume(parser);
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
                String roleName = parseQualifiedClassAttributeName(parser, ":does(");
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");

                if (!ClassRegistry.isClass(roleName)) {
                    ModuleOperators.require(new RuntimeScalar(NameNormalizer.moduleToFilename(roleName)));
                }
                if (!ClassRegistry.isClass(roleName)) {
                    throw PerlCompilerException.withSourceLocation(packageNode.getIndex(),
                            "Class :does attribute requires a role but \"" + roleName + "\" is not one",
                            parser.ctx.errorUtil);
                }
                @SuppressWarnings("unchecked")
                List<String> roles = (List<String>) packageNode.getAnnotation("doesRoles");
                if (roles == null) {
                    roles = new ArrayList<>();
                    packageNode.setAnnotation("doesRoles", roles);
                }
                roles.add(roleName);
            } else {
                // Unknown attribute - throw error for now
                throw new PerlCompilerException(parser.tokenIndex,
                        "Unknown class attribute: :" + token.text, parser.ctx.errorUtil);
            }
            token = TokenUtils.peek(parser);
        }
    }

    private static String parseQualifiedClassAttributeName(Parser parser, String attribute) {
        LexerToken token = TokenUtils.peek(parser);
        if (token.type != LexerTokenType.IDENTIFIER) {
            throw new PerlCompilerException(parser.tokenIndex,
                    "Expected class or role name after " + attribute, parser.ctx.errorUtil);
        }
        String name = TokenUtils.consume(parser).text;
        while (TokenUtils.peek(parser).text.equals("::")) {
            TokenUtils.consume(parser);
            token = TokenUtils.peek(parser);
            if (token.type != LexerTokenType.IDENTIFIER) {
                throw new PerlCompilerException(parser.tokenIndex,
                        "Expected identifier after '::'", parser.ctx.errorUtil);
            }
            name += "::" + TokenUtils.consume(parser).text;
        }
        return name;
    }

    /**
     * Parses an optional package block.
     *
     * @param parser      The Parser instance
     * @param nameNode    The IdentifierNode representing the package name
     * @param packageNode The OperatorNode representing the package declaration
     * @return A BlockNode if a block is present, null otherwise
     */
    public static BlockNode parseOptionalPackageBlock(Parser parser, IdentifierNode nameNode, OperatorNode packageNode) {
        LexerToken token;
        token = TokenUtils.peek(parser);
        if (token.type == LexerTokenType.OPERATOR && token.text.equals("{")) {
            // package NAME BLOCK
            // 
            // Two-scope design:
            // 1. Outer scope (scopeIndex): Created here for the package/class block
            // 2. Inner scope (blockScopeIndex): Created by ParseBlock for the block contents
            //
            // For packages: Both scopes exit normally during parseBlock
            // For classes: Inner scope exit is delayed until after ClassTransformer
            //              so methods can capture class-level lexical variables
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
            int scopeIndex = parser.ctx.symbolTable.enterScope();
            HintHashRegistry.enterScope(); // Save compile-time %^H

            boolean isClass = packageNode.getBooleanAnnotation("isClass");

            // Save the current package and class state to restore later
            String previousPackage = parser.ctx.symbolTable.getCurrentPackage();
            boolean previousPackageIsClass = parser.ctx.symbolTable.currentPackageIsClass();

            parser.ctx.symbolTable.setCurrentPackage(nameNode.name, isClass);

            // Set flag if we're entering a class block
            boolean wasInClassBlock = parser.isInClassBlock;
            String previousClassName = parser.currentClassName;
            if (isClass) {
                parser.isInClassBlock = true;
                parser.currentClassName = nameNode.name;
            }

            BlockNode block;
            int blockScopeIndex;

            try {
                if (isClass) {
                    // For classes, delay scope exit until after ClassTransformer runs
                    // This allows methods to capture class-level lexical variables
                    ParseBlock.BlockWithScope result = ParseBlock.parseBlock(parser, false);
                    block = result.block();
                    blockScopeIndex = result.scopeIndex();
                } else {
                    // For packages, exit scope normally
                    block = ParseBlock.parseBlock(parser);
                    blockScopeIndex = -1; // Already exited
                }
            } finally {
                // Always restore the isInClassBlock flag
                parser.isInClassBlock = wasInClassBlock;
                parser.currentClassName = previousClassName;
            }

            // Mark as scoped so BytecodeCompiler emits PUSH_PACKAGE (not SET_PACKAGE)
            // and BlockNode.visit() brackets the block with GET_LOCAL_LEVEL/POP_LOCAL_LEVEL
            // to restore the runtime package after the block exits.
            packageNode.setAnnotation("isScoped", Boolean.TRUE);

            // Insert packageNode as first statement in block
            block.elements.addFirst(packageNode);

            // Validate the closing brace before transforming/registering class methods.
            // An incomplete class block must not leak methods or generated accessors.
            token = TokenUtils.peek(parser);
            if (!(token.type == LexerTokenType.OPERATOR && token.text.equals("}"))) {
                if (isClass && blockScopeIndex >= 0) {
                    parser.ctx.symbolTable.exitScope(blockScopeIndex);
                }
                parser.ctx.symbolTable.setCurrentPackage(previousPackage, previousPackageIsClass);
                parser.ctx.symbolTable.exitScope(scopeIndex);
                HintHashRegistry.exitScope();
                // Perl reports "Missing right curly or square bracket" for truncated `package Foo {` at EOF;
                // TokenUtils.consume would emit a lexer-style "Expected token ... EOF" message
                // (uni/package.t, comp/package_block.t).
                if (token.type == LexerTokenType.EOF) {
                    parser.throwMissingRightCurlyOrSquareBracketError();
                }
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
            }

            // Transform class blocks
            // For classes: scope is still active, methods can capture lexicals
            // For packages: subroutines were already registered during parseBlock
            if (isClass) {
                block = ClassTransformer.transformClassBlock(block, nameNode.name, parser);

                // Register user-defined methods BEFORE exiting scope
                // This allows them to capture class-level lexicals
                @SuppressWarnings("unchecked")
                List<SubroutineNode> deferredMethods = (List<SubroutineNode>) block.getAnnotation("deferredMethods");
                if (deferredMethods != null) {
                    for (SubroutineNode method : deferredMethods) {
                        SubroutineParser.handleNamedSubWithFilter(parser, method.name, method.prototype,
                                method.attributes, (BlockNode) method.block, false, "method");
                    }
                }

                // NOW exit the block scope AFTER user-defined methods are registered
                parser.ctx.symbolTable.exitScope(blockScopeIndex);

                // Register generated methods WITH filtering (skip lexical sub/method hidden variables)
                SubroutineNode deferredConstructor = (SubroutineNode) block.getAnnotation("deferredConstructor");
                if (deferredConstructor != null) {
                    SubroutineParser.handleNamedSubWithFilter(parser, deferredConstructor.name, deferredConstructor.prototype,
                            deferredConstructor.attributes, (BlockNode) deferredConstructor.block, true, null);
                }

                @SuppressWarnings("unchecked")
                List<SubroutineNode> deferredAccessors = (List<SubroutineNode>) block.getAnnotation("deferredAccessors");
                if (deferredAccessors != null) {
                    for (SubroutineNode accessor : deferredAccessors) {
                        SubroutineParser.handleNamedSubWithFilter(parser, accessor.name, accessor.prototype,
                                accessor.attributes, (BlockNode) accessor.block, true, null);
                    }
                }

                SubroutineNode structValuesConstructor =
                        (SubroutineNode) block.getAnnotation("deferredStructValuesConstructor");
                if (structValuesConstructor != null) {
                    SubroutineParser.handleNamedSubWithFilter(parser,
                            structValuesConstructor.name, structValuesConstructor.prototype,
                            structValuesConstructor.attributes, (BlockNode) structValuesConstructor.block,
                            true, null);
                }

                // Restore the package context after class transformation
                parser.ctx.symbolTable.setCurrentPackage(previousPackage, previousPackageIsClass);
            } else {
                // For regular packages, just restore context (scope already exited)
                parser.ctx.symbolTable.setCurrentPackage(previousPackage, previousPackageIsClass);
            }

            // Exit the outer scope (from line 644)
            parser.ctx.symbolTable.exitScope(scopeIndex);
            HintHashRegistry.exitScope(); // Restore compile-time %^H

            if (!(TokenUtils.peek(parser).type == LexerTokenType.OPERATOR && TokenUtils.peek(parser).text.equals("}"))) {
                parser.throwMissingRightCurlyOrSquareBracketError();
            }
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
            block.setAnnotation("postBlockHintHashId", HintHashRegistry.snapshotCurrentHintHash());
            return block;
        }
        return null;
    }

    /**
     * Parses an optional package version.
     *
     * @param parser The Parser instance
     * @return A String representing the package version, or null if not present
     */
    public static Node parseOptionalPackageVersion(Parser parser, boolean expressionVstring) {
        LexerToken token;
        token = TokenUtils.peek(parser);
        if (token.type == LexerTokenType.NUMBER) {
            return parseNumber(parser, TokenUtils.consume(parser));
        }
        if (token.type == LexerTokenType.IDENTIFIER && token.text.matches("v\\d+(\\.\\d+)*")) {
            if (expressionVstring) {
                return parseVstring(parser, TokenUtils.consume(parser).text, parser.tokenIndex);
            }
            // A version literal after `package`, `use`, or a class :isa
            // attribute is not an ordinary Perl v-string expression.  Keep
            // its source spelling so version comparison can interpret it as
            // a version; parsing it as a v-string would turn v20171214 into
            // an invalid Unicode code point and loses zero-padded components.
            LexerToken versionToken = TokenUtils.consume(parser);
            StringBuilder version = new StringBuilder(versionToken.text);
            while (TokenUtils.peek(parser).text.equals(".")
                    && parser.tokenIndex + 1 < parser.tokens.size()
                    && parser.tokens.get(parser.tokenIndex + 1).type == LexerTokenType.NUMBER) {
                version.append(TokenUtils.consume(parser).text);
                version.append(TokenUtils.consume(parser).text);
            }
            return new StringNode(version.toString(), parser.tokenIndex);
        }
        return null;
    }

    /**
     * Package declarations accept a deliberately narrower version grammar
     * than ordinary numeric expressions or {@code version->new}.  Validate it
     * before the general number parser can reinterpret a malformed version as
     * an octal number, an expression, or a bareword.
     */
    private static void validatePackageVersion(Parser parser) {
        int index = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        if (index >= parser.tokens.size()) {
            return;
        }

        LexerToken first = parser.tokens.get(index);
        if ((first.type == LexerTokenType.OPERATOR && (first.text.equals(";") || first.text.equals("{")))
                || first.type == LexerTokenType.EOF) {
            return;
        }

        StringBuilder candidate = new StringBuilder();
        for (int i = index; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type == LexerTokenType.WHITESPACE || token.type == LexerTokenType.NEWLINE) {
                continue;
            }
            if (token.type == LexerTokenType.NUMBER || token.type == LexerTokenType.IDENTIFIER
                    || (token.type == LexerTokenType.OPERATOR && token.text.equals("."))) {
                candidate.append(token.text);
                continue;
            }
            break;
        }

        String version = candidate.toString();
        if (version.isEmpty()) {
            return;
        }
        if (version.matches("(?:0|[1-9]\\d*)(?:\\.\\d+)?")
                || version.matches("v(?:0|[1-9]\\d*)(?:\\.\\d{1,3}){2,}")) {
            return;
        }

        String diagnostic;
        if (version.startsWith(".")) {
            diagnostic = "0 before decimal required";
        } else if (version.startsWith("v")) {
            String body = version.substring(1);
            if (body.contains("_")) {
                diagnostic = "underscore";
            } else if (body.matches("0\\d+(?:\\.\\d+)*")) {
                diagnostic = "no leading zeros";
            } else if (!body.matches("\\d+(?:\\.\\d+)*") || body.chars().filter(c -> c == '.').count() < 2) {
                diagnostic = "dotted-decimal versions require at least three parts";
            } else if (hasOversizedDottedComponent(body)) {
                diagnostic = "maximum 3 digits between decimals";
            } else {
                diagnostic = "non-numeric data";
            }
        } else if (version.matches("\\d+\\.(?:[^\\d].*)?")) {
            diagnostic = "fractional part required";
        } else if (version.matches("\\d.*_") || version.matches("\\d.*_.*")) {
            diagnostic = "underscore";
        } else if (version.matches("0\\d.*")) {
            diagnostic = "no leading zeros";
        } else if (version.matches("\\d+(?:\\.\\d+){2,}")) {
            diagnostic = "dotted-decimal versions must begin with 'v'";
        } else {
            diagnostic = "non-numeric data";
        }
        throw new PerlCompilerException(parser.tokenIndex,
                "Invalid version format (" + diagnostic + ")", parser.ctx.errorUtil);
    }

    private static boolean hasOversizedDottedComponent(String version) {
        for (String component : version.split("\\.")) {
            if (component.length() > 3) {
                return true;
            }
        }
        return false;
    }

    /**
     * Apply source filters to remaining tokens after a use statement installed a filter.
     * <p>
     * This implements the "token rejoin and re-tokenize" approach described in the design doc:
     * 1. Rejoin remaining tokens back to source text
     * 2. Apply the installed filters
     * 3. Re-tokenize the filtered source
     * 4. Replace the remaining tokens in the parser
     *
     * @param parser The Parser instance with tokens to filter
     */
    static void applySourceFilterToRemainingTokens(Parser parser) {
        int currentPos = parser.tokenIndex;

        // Step 1: Rejoin remaining tokens back to source text
        // Skip EOF tokens as they contain invalid characters
        StringBuilder sb = new StringBuilder();
        for (int i = currentPos; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type != LexerTokenType.EOF) {
                sb.append(token.text);
            }
        }
        String remainingSource = sb.toString();
        boolean consumedLeadingLineBreak = false;
        if (remainingSource.startsWith("\r\n")) {
            remainingSource = remainingSource.substring(2);
            consumedLeadingLineBreak = true;
        } else if (remainingSource.startsWith("\n") || remainingSource.startsWith("\r")) {
            remainingSource = remainingSource.substring(1);
            consumedLeadingLineBreak = true;
        }

        // Test::More::use_ok compiles `use Module; 1;` in a nested eval. A
        // source filter installed by that use belongs to the enclosing source;
        // the synthetic true expression is only the eval result and may not be
        // valid input to the filter. Continue from the suspended outer parser.
        if (parser.parsingEvalString && "1;".equals(remainingSource.trim())) {
            Parser enclosingParser = ParserExtensionRegistry.getActiveParser();
            if (enclosingParser != null && enclosingParser != parser) {
                enclosingParser.deferSourceFilter();
            }
            return;
        }

        // Step 2: Apply the installed filters
        String filteredSource = FilterUtilCall.applyFilters(remainingSource);

        // If the source wasn't changed, nothing to do
        if (filteredSource.equals(remainingSource)) {
            // `Test::More::use_ok` compiles a synthetic `use Module; 1;`
            // string during BEGIN. A source filter installed by that use
            // sees only the trailing `1;` in the eval parser; keep it pending
            // so the enclosing file parser can apply it to the caller's
            // source after BEGIN completes.
            if (parser.parsingEvalString && FilterUtilCall.hasActiveFilters()) {
                FilterUtilCall.markFilterInstalled();
            }
            return;
        }

        if (CompilerOptions.DEBUG_ENABLED) {
            parser.ctx.logDebug("Source filter applied. Before: " + remainingSource.length() + " chars, After: " + filteredSource.length() + " chars");
        }

        // Step 3: Re-tokenize the filtered source
        Lexer lexer = new Lexer(filteredSource);
        List<LexerToken> newTokens = lexer.tokenize();
        if (consumedLeadingLineBreak) {
            newTokens.add(0, new LexerToken(LexerTokenType.NEWLINE, "\n"));
        }

        // Step 4: Replace remaining tokens with filtered tokens
        // Keep tokens[0..currentPos-1], replace tokens from currentPos onwards with newTokens
        // Since parser.tokens is final, we modify the list in place
        int tokensToRemove = parser.tokens.size() - currentPos;
        for (int i = 0; i < tokensToRemove; i++) {
            parser.tokens.remove(parser.tokens.size() - 1);  // Remove from end
        }
        parser.tokens.addAll(newTokens);

        // Update the ErrorMessageUtil with the new token list
        parser.ctx.errorUtil.updateTokens(parser.tokens);

        // Clear the filter after applying (it's been consumed)
        FilterUtilCall.clearFilters();
    }
}
