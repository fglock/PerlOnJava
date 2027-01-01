package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.frontend.analysis.ConstantFoldingVisitor;
import org.perlonjava.frontend.analysis.RegexLiteralAnalyzer;
import org.perlonjava.frontend.analysis.CvOptree;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.operators.RuntimeTransliterate;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.PerlParserException;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.perlonjava.frontend.parser.OperatorParser.ensureOneOperand;
import static org.perlonjava.frontend.parser.PrototypeArgs.consumeArgsWithPrototype;
import static org.perlonjava.frontend.parser.TokenUtils.consume;
import static org.perlonjava.frontend.parser.TokenUtils.peek;

/**
 * The ParseInfix class is responsible for parsing infix operations in the source code.
 * It handles binary operators, ternary operators, and special cases like method calls and subscripts.
 */
public class ParseInfix {

    private static OperatorNode typedFieldVariable(Node node) {
        if (node instanceof OperatorNode operator) {
            if (("$".equals(operator.operator) || "@".equals(operator.operator)
                    || "%".equals(operator.operator))
                    && operator.operand instanceof IdentifierNode) {
                return operator;
            }
            return typedFieldVariable(operator.operand);
        }
        if (node instanceof ListNode list && list.elements.size() == 1) {
            return typedFieldVariable(list.elements.getFirst());
        }
        if (node instanceof BlockNode block && block.elements.size() == 1) {
            return typedFieldVariable(block.elements.getFirst());
        }
        return null;
    }

    private static void validateTypedFields(
            Parser parser, Node left, HashLiteralNode keys, int tokenIndex) {
        OperatorNode variable = typedFieldVariable(left);
        if (variable == null || !(variable.operand instanceof IdentifierNode identifier)) return;
        SymbolTable.SymbolEntry entry = parser.ctx.symbolTable
                .getSymbolEntry(variable.operator + identifier.name);
        if (entry == null || !(entry.ast() instanceof OperatorNode declared)) return;
        Object typeValue = declared.getAnnotation("varType");
        if (!(typeValue instanceof String typeName)) return;
        String fieldsName = typeName + "::FIELDS";
        // A forward declaration such as `sub FIELDS;` does not create the
        // legacy fields hash. Avoid auto-vivifying an empty %FIELDS merely
        // while parsing a hash dereference, which would falsely reject every
        // key as an unknown class field.
        if (!GlobalVariable.existsGlobalHash(fieldsName)
                && !GlobalVariable.isDeclaredGlobalHash(fieldsName)) return;
        for (Node key : keys.elements) {
            String name = key instanceof StringNode string ? string.value
                    : key instanceof IdentifierNode id ? id.name : null;
            if (name != null && !hasFieldInClassHierarchy(typeName, name, new HashSet<>())) {
                throw PerlCompilerException.withSourceLocation(tokenIndex,
                        "No such class field \"" + name + "\" in variable $"
                                + identifier.name + " of type " + typeName,
                        parser.ctx.errorUtil);
            }
        }
    }

    /**
     * `fields` declarations are inherited through @ISA. A typed variable of
     * a child class may therefore access fields declared by any ancestor,
     * even though those names are absent from the child's own %FIELDS hash.
     */
    private static boolean hasFieldInClassHierarchy(String className, String fieldName,
            Set<String> visited) {
        if (!visited.add(className)) return false;

        String fieldsName = className + "::FIELDS";
        if ((GlobalVariable.existsGlobalHash(fieldsName)
                || GlobalVariable.isDeclaredGlobalHash(fieldsName))
                && GlobalVariable.getGlobalHash(fieldsName).containsKey(fieldName)) {
            return true;
        }

        for (RuntimeScalar parent : GlobalVariable.getGlobalArray(className + "::ISA").elements) {
            if (hasFieldInClassHierarchy(parent.toString(), fieldName, visited)) return true;
        }
        return false;
    }

    // Non-chainable comparison operators (cannot be chained with any operator)
    private static final Set<String> NON_CHAINABLE_COMPARISON_OPS = Set.of("<=>", "cmp", "~~");

    // Non-chainable relational operators (cannot be chained with any operator)
    private static final Set<String> NON_CHAINABLE_RELATIONAL_OPS = Set.of("isa");

    // Chainable equality operators (can chain with each other)
    private static final Set<String> CHAINABLE_EQUALITY_OPS =
            Set.of("==", "!=", "===", "!==", "eq", "ne", "equ", "neu");

    // Chainable relational operators (can chain with each other)
    private static final Set<String> CHAINABLE_RELATIONAL_OPS = Set.of("<", ">", "<=", ">=", "lt", "gt", "le", "ge");

    /**
     * Parses infix operators and their right-hand operands.
     * This method handles binary operators, ternary operators, and special cases like method calls and subscripts.
     *
     * @param parser     The parser instance used for parsing.
     * @param left       The left-hand operand of the infix operation.
     * @param precedence The current precedence level for parsing.
     * @return A node representing the parsed infix operation.
     * @throws PerlCompilerException If there's an unexpected infix operator or syntax error.
     */
    public static Node parseInfixOperation(Parser parser, Node left, int precedence) {
        LexerToken token = TokenUtils.consume(parser);
        int operatorIndex = Math.max(0, parser.tokenIndex - 1);

        Node right;

        // A STRING token in infix position is the lexer's representation of
        // a non-operator Unicode character.  Report it directly instead of
        // allowing statement recovery to reduce it to a generic syntax error.
        if (token.type == LexerTokenType.STRING && !token.text.isEmpty()) {
            int cp = token.text.codePointAt(0);
            // A NUL embedded in a bareword is reported as a syntax error,
            // including when it arrives after the left operand of require.
            if (cp == 0) {
                parser.throwCleanError("syntax error");
            }
            OperatorNode namedVariable = typedFieldVariable(left);
            if (cp == 0x24E6 && namedVariable != null
                    && namedVariable.operand instanceof IdentifierNode identifier) {
                String following = TokenUtils.peek(parser).text;
                var loc = parser.ctx.errorUtil.getSourceLocationAccurate(operatorIndex);
                throw new PerlParserException("\\x{24E6} is a \\w char that isn't valid in a name;"
                        + " marked by <-- HERE after " + identifier.name + token.text
                        + "<-- HERE " + following + " at " + loc.fileName()
                        + " line " + loc.lineNumber() + ".");
            }
            parser.throwUnrecognizedCharacter(operatorIndex, token.text);
        }

        if (ParserTables.INFIX_OP.contains(token.text)) {
            String operator = token.text;

            if (operator.equals("===") || operator.equals("!==")
                    || operator.equals("equ") || operator.equals("neu")) {
                warnExperimentalEqualityOperator(parser, operator, operatorIndex);
            }

            // Check if left operand is a DECLARED REFERENCE (my \$a, our \@arr, etc.)
            // Most operators cannot be applied to declared references
            if (left instanceof OperatorNode leftOp) {
                String declOperator = leftOp.operator;
                boolean isDeclaredReference = leftOp.getBooleanAnnotation("isDeclaredReference");

                if (isDeclaredReference &&
                        ("my".equals(declOperator) || "our".equals(declOperator) ||
                                "state".equals(declOperator) || "local".equals(declOperator))) {

                    // Allow assignment operators and comma (special handling)
                    boolean isAllowedOperator =
                            operator.equals("=") || operator.equals(",") ||
                                    operator.endsWith("="); // +=, -=, .=, etc.

                    if (!isAllowedOperator) {
                        // Get operator name for error message
                        String opName = switch (operator) {
                            case "**" -> "exponentiation (**)";
                            case "+" -> "addition (+)";
                            case "-" -> "subtraction (-)";
                            case "*" -> "multiplication (*)";
                            case "/" -> "division (/)";
                            case "%" -> "modulus (%)";
                            case "x" -> "repetition (x)";
                            case "." -> "concatenation (.)";
                            case ".." -> "range (..)";
                            case "..." -> "flip-flop (...)";
                            case "<<", ">>" -> "shift (" + operator + ")";
                            case "<", ">", "<=", ">=", "==", "!=" -> "comparison (" + operator + ")";
                            case "lt", "gt", "le", "ge", "eq", "ne", "cmp", "<=>" -> "comparison (" + operator + ")";
                            case "~~" -> "smartmatch (~~)";
                            case "&", "|", "^" -> "bitwise (" + operator + ")";
                            case "&&", "||", "//" -> "logical (" + operator + ")";
                            case "and", "or", "xor" -> "logical (" + operator + ")";
                            default -> operator + " (" + operator + ")";
                        };

                        throw new PerlCompilerException(
                                parser.tokenIndex,
                                "Can't declare " + opName + " in " + declOperator,
                                parser.ctx.errorUtil
                        );
                    }
                }
            }

            boolean operatorEnabled = switch (operator) {
                case "isa" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("isa");
                case "&.", "|.", "^.", "&.=", "|.=", "^.=" ->
                        parser.ctx.symbolTable.isFeatureCategoryEnabled("bitwise");
                case "&", "|", "^", "&=", "|=", "^=" -> {
                    if (parser.ctx.symbolTable.isFeatureCategoryEnabled("bitwise")) {
                        operator = "binary" + operator;
                    }
                    yield true;
                }
                default -> true;
            };
            if (!operatorEnabled) {
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
            }

            // `defined` parses a direct `&name` as a CODE-slot probe by
            // setting parsingTakeReference. That mode must not leak through
            // an assignment: in `defined(my $x = &name)`, Perl calls name
            // (sharing @_) and tests the assigned result.
            boolean callAmpersandOnAssignmentRhs = parser.parsingTakeReference
                    && operator.equals("=");
            boolean dynamicGlobAssignmentRhs = operator.equals("=")
                    && left instanceof OperatorNode glob
                    && glob.operator.equals("*")
                    && (glob.operand instanceof BlockNode
                        || glob.getBooleanAnnotation("explicitGlobDereference"));
            if (callAmpersandOnAssignmentRhs) {
                parser.parsingTakeReference = false;
            }
            boolean previousDynamicGlobAssignmentRhs = parser.parsingDynamicGlobAssignmentRhs;
            parser.parsingDynamicGlobAssignmentRhs = dynamicGlobAssignmentRhs;
            try {
                right = parser.parseExpression(precedence);
            } finally {
                parser.parsingDynamicGlobAssignmentRhs = previousDynamicGlobAssignmentRhs;
                if (callAmpersandOnAssignmentRhs) {
                    parser.parsingTakeReference = true;
                }
            }
            if (right == null) {
                // Report an incomplete infix expression at its operator.  By
                // the time parseExpression returns null, tokenIndex points at
                // the terminator (or the next statement), which shifts Perl's
                // diagnostic to the following source line.
                int errorIndex = Math.max(0, parser.tokenIndex - 1);
                // If parsing crossed a statement boundary while looking for
                // the missing operand, back up to the final token before the
                // newline rather than blaming the first token of the next
                // statement.
                if (parser.tokenIndex < parser.tokens.size()
                        && parser.tokens.get(parser.tokenIndex).type != LexerTokenType.OPERATOR) {
                    int scan = errorIndex;
                    while (scan > 0 && parser.tokens.get(scan).type != LexerTokenType.NEWLINE) {
                        scan--;
                    }
                    if (parser.tokens.get(scan).type == LexerTokenType.NEWLINE && scan > 0) {
                        errorIndex = scan - 1;
                    }
                }
                throw new PerlCompilerException(errorIndex, "syntax error", parser.ctx.errorUtil);
            }

            if (operator.equals("..") || operator.equals("...") || operator.equals("~~")) {
                // A bare /.../ is normally a match against $_, but ranges
                // and smartmatch consume a regex value instead (for example
                // /x/ ~~ @values).  Preserve it as quoteRegex on either side.
                if (left instanceof OperatorNode operatorNode && operatorNode.operator.equals("matchRegex")) {
                    OperatorNode quoted = new OperatorNode("quoteRegex", operatorNode.operand, operatorNode.tokenIndex);
                    quoted.setAnnotation("regexWarningsEnabled", operatorNode.getAnnotation("regexWarningsEnabled"));
                    quoted.setAnnotation("regexWarningsFatal", operatorNode.getAnnotation("regexWarningsFatal"));
                    quoted.setAnnotation("regexWarningBits", operatorNode.getAnnotation("regexWarningBits"));
                    left = quoted;
                }
                if (right instanceof OperatorNode operatorNode && operatorNode.operator.equals("matchRegex")) {
                    OperatorNode quoted = new OperatorNode("quoteRegex", operatorNode.operand, operatorNode.tokenIndex);
                    quoted.setAnnotation("regexWarningsEnabled", operatorNode.getAnnotation("regexWarningsEnabled"));
                    quoted.setAnnotation("regexWarningsFatal", operatorNode.getAnnotation("regexWarningsFatal"));
                    quoted.setAnnotation("regexWarningBits", operatorNode.getAnnotation("regexWarningBits"));
                    right = quoted;
                }
            }

            // Validate operator chaining rules (Perl 5.32+)
            validateOperatorChaining(parser, operator, left, right);

            // Check for "my() in false conditional" (Perl 5.30+, RT #133543)
            // Catches patterns like: 0 && my $x; or 1 || my %h;
            checkMyInFalseConditional(operator, left, right);

            // Validate that state variables are not initialized in list context
            if (operator.equals("=")) {
                validateNoStateInListAssignment(parser, left);
                validateConstantItemListLvalue(parser, left);
                validateKnownSubroutineLvalue(parser, left, right);
                validateAggregateSubstrVecLvalue(parser, left, right);
            }

            if ((operator.equals("=~") || operator.equals("!~"))
                    && !isRegexOperator(right)) {
                String flags = StringParser.addLexicalRegexContext(parser.ctx, "");
                ListNode regexOperand = new ListNode(new ArrayList<>(List.of(right,
                        new StringNode(flags, right.getIndex()))), right.getIndex());
                if (right instanceof StringNode) {
                    StringParser.captureLexicalNamedCharacterTranslator(
                            regexOperand, right.getIndex(), parser.ctx);
                }
                right = new OperatorNode("quoteRegex", regexOperand, right.getIndex());
            }

            rejectAggregateBitwiseAssignment(parser, operator, left, right);

            if (isAssignmentOperator(operator)) {
                String mutatedLexical = directScalarLexicalName(left);
                if (mutatedLexical != null) {
                    parser.noteLexicalConstantMutation(mutatedLexical, operatorIndex);
                }
                String refaliasLexical = refaliasDeclarationName(right);
                if (refaliasLexical != null) {
                    parser.noteRefaliasLexical(refaliasLexical);
                }
            }

            if (operator.equals("=~") || operator.equals("!~")) {
                warnAggregateRegexBinding(parser, left, right, operatorIndex);
                rejectAggregateRegexMutation(parser, left, right);
            }

            BinaryOperatorNode node = new BinaryOperatorNode(operator, left, right, parser.tokenIndex);
            if (operator.equals("=")) {
                DeparseSource.noteAssignment(parser, node, operatorIndex);
            }

            // Annotate integer-sensitive operators with the parse-time `use integer`
            // state. Lazy sub compilation and interpreter fallback may emit code long
            // after the parser's lexical hint stack has moved on.
            switch (operator) {
                case "+", "-", "*", "/", "%", "&", "|", "^", "<<", ">>",
                     "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=",
                     "binary&", "binary|", "binary^", "binary&=", "binary|=", "binary^=", "===", "!==" ->
                        node.setAnnotation("useInteger",
                                parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER));
                default -> {
                }
            }

            return node;
        }

        switch (token.text) {
            case ",":
            case "=>":
                boolean forceListSnapshot = token.text.equals(",")
                        && left instanceof ListNode leftList
                        && leftList.elements.isEmpty();
                if (token.text.equals("=>") && left instanceof IdentifierNode) {
                    // Autoquote - Convert IdentifierNode to StringNode.
                    // Strip trailing "::" so that `Foo::Bar:: => ...` autoquotes to "Foo::Bar",
                    // matching Perl 5's behavior for package-name barewords.
                    String name = ((IdentifierNode) left).name;
                    if (name.endsWith("::") && !name.equals("::")) {
                        name = name.substring(0, name.length() - 2);
                    }
                    left = new StringNode(name, ((IdentifierNode) left).tokenIndex);
                }
                token = peek(parser);
                if (token.type == LexerTokenType.EOF || ListParser.isListTerminator(parser, token) || token.text.equals(",") || token.text.equals("=>")) {
                    // "postfix" comma
                    return ListNode.makeList(left);
                }
                right = parser.parseExpression(precedence);
                ListNode combined = ListNode.makeList(left, right);
                if (forceListSnapshot) {
                    // Perl code uses `((), @array)` to force a structural copy of
                    // the iteration list while retaining aliases to its scalar
                    // elements.  Do not erase that distinction when flattening
                    // the comma expression into a ListNode.
                    combined.setAnnotation("forceListSnapshot", true);
                }
                return combined;
            case "?":
                // Handle ternary operator
                Node middle = parser.parseExpression(0);
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, ":");
                right = parser.parseExpression(precedence);
                return new TernaryOperatorNode(token.text, left, middle, right, parser.tokenIndex);
            case "->":
                // Handle method calls and subscripts
                String nextText = peek(parser).text;
                switch (nextText) {
                    case "(":
                        TokenUtils.consume(parser);
                        right = new ListNode(ListParser.parseList(parser, ")", 0), parser.tokenIndex);
                        // If a bareword has no compile-time CV, Perl parses
                        // Foo::bar->(LIST) as a late-bound named call. A
                        // defined bareword follows coderef semantics below.
                        if (left instanceof IdentifierNode unresolvedName) {
                            OperatorNode directCall = new OperatorNode("&", unresolvedName,
                                    unresolvedName.getIndex());
                            directCall.setAnnotation("directNamedCall", true);
                            directCall.setAnnotation("parseTimeCodeRef",
                                    GlobalVariable.getGlobalCodeRefForFreshLookup(unresolvedName.name));
                            directCall.setAnnotation("subroutineKnownAtParseTime", false);
                            return new BinaryOperatorNode("(", directCall, right, parser.tokenIndex);
                        }
                        // If the left side is already an explicit call such
                        // as `fact3()`, invoke its returned coderef. Bareword
                        // late-bound calls such as `Foo::bar->(LIST)` are
                        // handled above while the left side is still an
                        // IdentifierNode.
                        if (left instanceof OperatorNode op && isArrowReassociatingUnaryOperator(op.operator)) {
                            Node arrowLeft = coderefArrowLeft(op.operand);
                            BinaryOperatorNode arrowCall = new BinaryOperatorNode(token.text,
                                    arrowLeft,
                                    right,
                                    parser.tokenIndex);
                            return new OperatorNode(op.operator, arrowCall, op.getIndex());
                        }
                        left = coderefArrowLeft(left);
                        BinaryOperatorNode call = new BinaryOperatorNode(token.text,
                                left, right, parser.tokenIndex);
                        recordDeparseScalarCall(parser, call, operatorIndex);
                        return call;
                    case "**":
                        // Postfix GLOB dereference: $ref->**
                        // Equivalent to prefix glob deref `*$ref`.
                        TokenUtils.consume(parser);
                        OperatorNode globDeref = new OperatorNode("*", left, parser.tokenIndex);
                        globDeref.setAnnotation("postfixDeref", true);
                        return globDeref;
                    case "*":
                        // Postfix glob slot access: $ref->*{IO} or $ref->*{CODE}
                        // Parse as *$ref{...}
                        TokenUtils.consume(parser); // consume '*'
                        if (peek(parser).text.equals("{")) {
                            TokenUtils.consume(parser); // consume '{'
                            right = new HashLiteralNode(parseHashSubscript(parser), parser.tokenIndex);
                            OperatorNode globForSlot = new OperatorNode("*", left, parser.tokenIndex);
                            globForSlot.setAnnotation("postfixDeref", true);
                            return new BinaryOperatorNode("{",
                                    globForSlot,
                                    right,
                                    parser.tokenIndex);
                        }
                        throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                    case "{":
                        TokenUtils.consume(parser);
                        right = new HashLiteralNode(parseHashSubscript(parser), parser.tokenIndex);
                        validateTypedFields(parser, left, (HashLiteralNode) right, parser.tokenIndex);
                        return new BinaryOperatorNode(token.text, left, right, parser.tokenIndex);
                    case "[":
                        TokenUtils.consume(parser);
                        right = new ArrayLiteralNode(parseArraySubscript(parser), parser.tokenIndex);
                        return new BinaryOperatorNode(token.text, left, right, parser.tokenIndex);
                    case "@*":
                        TokenUtils.consume(parser);
                        return new OperatorNode("@", left, parser.tokenIndex);
                    case "$*":
                        TokenUtils.consume(parser);
                        return new OperatorNode("$", left, parser.tokenIndex);
                    case "%*":
                        TokenUtils.consume(parser);
                        return new OperatorNode("%", left, parser.tokenIndex);
                    case "&*":
                        TokenUtils.consume(parser);
                        // A postfix code dereference normally invokes the
                        // referenced subroutine.  Under \ (or another
                        // reference-taking parser context), Perl instead
                        // exposes the CODE lvalue so the outer operator can
                        // return the coderef itself: \'Name'->&* is \&Name.
                        if (parser.parsingTakeReference) {
                            return new OperatorNode("&", left, parser.tokenIndex);
                        }
                        return new BinaryOperatorNode("(",
                                left,
                                ParserNodeUtils.atUnderscore(parser),
                                parser.tokenIndex);
                    case "$#":
                        // ->$#*
                        TokenUtils.consume(parser);
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "*");
                        left = ensureOneOperand(parser, token, left);
                        return new OperatorNode("$#",
                                left,
                                parser.tokenIndex);
                    case "@":
                        // ->@[0,-1];
                        TokenUtils.consume(parser);
                        right = ParsePrimary.parsePrimary(parser);
                        if (right instanceof HashLiteralNode) {
                            return new BinaryOperatorNode("{",
                                    new OperatorNode("@", left, parser.tokenIndex),
                                    right,
                                    parser.tokenIndex);
                        } else if (right instanceof ArrayLiteralNode) {
                            return new BinaryOperatorNode("[",
                                    new OperatorNode("@", left, parser.tokenIndex),
                                    right,
                                    parser.tokenIndex);
                        } else {
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                        }
                    case "%":
                        // ->%{key-list} or ->%[index-list]
                        // Parse similar to ->@{}/->@[] but using % as the sigil.
                        TokenUtils.consume(parser);
                        right = ParsePrimary.parsePrimary(parser);
                        if (right instanceof HashLiteralNode) {
                            return new BinaryOperatorNode("{",
                                    new OperatorNode("%", left, parser.tokenIndex),
                                    right,
                                    parser.tokenIndex);
                        } else if (right instanceof ArrayLiteralNode) {
                            return new BinaryOperatorNode("[",
                                    new OperatorNode("%", left, parser.tokenIndex),
                                    right,
                                    parser.tokenIndex);
                        } else {
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                        }
                    case "&":
                        // Handle lexical method calls: $obj->&priv()
                        TokenUtils.consume(parser); // consume '&'

                        // Parse the method name
                        LexerToken methodToken = peek(parser);
                        if (methodToken.type != LexerTokenType.IDENTIFIER) {
                            throw new PerlCompilerException(parser.tokenIndex, "Expecting method name after ->&", parser.ctx.errorUtil);
                        }
                        String methodName = methodToken.text;
                        int methodTokenIndex = parser.tokenIndex;
                        TokenUtils.consume(parser); // consume method name

                        // Look up the lexical method in the symbol table
                        String lexicalKey = "&" + methodName;
                        SymbolTable.SymbolEntry entry = parser.ctx.symbolTable.getSymbolEntry(lexicalKey);

                        if (entry != null && entry.ast() instanceof OperatorNode varNode) {
                            // A lexical method call is a direct CV call with the
                            // invocant prepended. It does not perform package or
                            // inheritance method lookup.
                            String hiddenVarName = (String) varNode.getAnnotation("hiddenVarName");
                            String storageName = hiddenVarName;
                            if (!varNode.getBooleanAnnotation("runtimeLexicalSub")
                                    && varNode.getAnnotation("declaringPackage") instanceof String declaringPackage
                                    && hiddenVarName != null && !hiddenVarName.contains("::")) {
                                storageName = declaringPackage + "::" + hiddenVarName;
                            }
                            if (hiddenVarName == null) {
                                throw new PerlCompilerException(parser.tokenIndex,
                                        "Lexical method has no storage", parser.ctx.errorUtil);
                            }
                            OperatorNode codeRef = new OperatorNode("$",
                                    new IdentifierNode(storageName, methodTokenIndex), methodTokenIndex);
                            SymbolTable.SymbolEntry hiddenEntry = parser.ctx.symbolTable
                                    .getSymbolEntry("$" + hiddenVarName);
                            if (hiddenEntry != null && hiddenEntry.ast() instanceof OperatorNode hiddenVar) {
                                codeRef.id = hiddenVar.id;
                            }

                            ListNode args = new ListNode(parser.tokenIndex);
                            args.elements.add(left);
                            if (peek(parser).text.equals("(")) {
                                ListNode explicitArgs = consumeArgsWithPrototype(parser, null);
                                args.elements.addAll(explicitArgs.elements);
                            }
                            return new BinaryOperatorNode("(", codeRef, args, parser.tokenIndex);
                        }

                        // Not a lexical method - call the current package's CV
                        // directly with the invocant. `->&` bypasses method
                        // dispatch and inheritance, so retaining the outer `->`
                        // node would change its semantics and produce an
                        // unsupported nested-call shape.
                        Node methodRef = new OperatorNode("&", new IdentifierNode(methodName, parser.tokenIndex), parser.tokenIndex);
                        ListNode callArgs = new ListNode(parser.tokenIndex);
                        callArgs.elements.add(left);
                        if (peek(parser).text.equals("(")) {
                            ListNode explicitArgs = consumeArgsWithPrototype(parser, null);
                            callArgs.elements.addAll(explicitArgs.elements);
                        }
                        return new BinaryOperatorNode("(", methodRef, callArgs, parser.tokenIndex);
                    default:
                        boolean savedParsingForLoopVariable = parser.parsingForLoopVariable;
                        try {
                            if (nextText.equals("$")) {
                                // Method call with ->$var or ->$var()
                                parser.parsingForLoopVariable = true;
                                right = parser.parseExpression(precedence);
                                parser.parsingForLoopVariable = false;
                                if (peek(parser).text.equals("(")) {
                                    // Method call with ->$var()
                                    ListNode args = consumeArgsWithPrototype(parser, null);
                                    right = new BinaryOperatorNode("(", right, args, parser.tokenIndex);
                                }
                            } else {
                                // Method call with ->method or ->method()
                                parser.parsingForLoopVariable = false;
                                right = SubroutineParser.parseSubroutineCall(parser, true);
                                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("method call -> " + right);
                            }
                        } finally {
                            parser.parsingForLoopVariable = savedParsingForLoopVariable;
                        }

                        if (right instanceof BinaryOperatorNode && ((BinaryOperatorNode) right).operator.equals("(")) {
                            // Right has parameter list
                        } else {
                            // Insert an empty parameter list
                            right = new BinaryOperatorNode("(", right, new ListNode(parser.tokenIndex), parser.tokenIndex);
                        }

                        Map<String, List<String>> autoboxBindings =
                                parser.ctx.symbolTable.getAutoboxBindings();
                        // Autobox treats direct aggregate variables as references
                        // when it is lexically enabled: @a->method and %h->method
                        // pass \@a and \%h respectively. Keep ordinary Perl
                        // method parsing unchanged outside an active autobox scope.
                        if (!autoboxBindings.isEmpty()) {
                            left = referenceAggregateMethodInvocant(left, parser.tokenIndex);
                        }
                        BinaryOperatorNode methodCall = new BinaryOperatorNode(
                                token.text, left, right, parser.tokenIndex);
                        // A package/bareword invocant is a class name (for
                        // example Foo->new), even when it happens to look like
                        // an autoboxed native string.
                        if (!autoboxBindings.isEmpty() && !isPackageMethodInvocant(left)) {
                            methodCall.setAnnotation("autoboxBindings", autoboxBindings);
                        }
                        return methodCall;
                }
            case "(":
                // Handle function calls
                ListNode callArguments = new ListNode(
                        ListParser.parseList(parser, ")", 0), parser.tokenIndex);
                right = callArguments;
                // After a brace-terminated statement, Perl's COP can be
                // re-armed by a following __LINE__ argument.  Preserve that
                // source location for an immediately-invoked anonymous sub
                // nested as the call's first argument (perl #115768).
                if (callArguments.elements.size() >= 2
                        && callArguments.elements.get(0) instanceof BinaryOperatorNode invocation
                        && "->".equals(invocation.operator)
                        && invocation.left instanceof SubroutineNode
                        && callArguments.elements.get(1) instanceof AbstractNode lineNode
                        && lineNode.getBooleanAnnotation("sourcePseudoLine")) {
                    invocation.setAnnotation("callerLineTokenOverride", lineNode.getIndex());
                }
                return new BinaryOperatorNode(token.text, left, right, parser.tokenIndex);
            case "{":
                // Handle hash subscripts
                List<Node> hashKeys = parseHashSubscript(parser);
                right = new HashLiteralNode(hashKeys, parser.tokenIndex);
                validateTypedFields(parser, left, (HashLiteralNode) right, parser.tokenIndex);
                warnSingleElementSlice(parser, left, hashKeys, operatorIndex, '{', '}');
                // Check if left is $$var and transform to $var->{...}
                if (left instanceof OperatorNode leftOp && leftOp.operator.equals("$")
                        && leftOp.operand instanceof OperatorNode innerOp && innerOp.operator.equals("$")) {
                    // Transform $$var{...} to $var->{...}
                    return new BinaryOperatorNode("->", innerOp, right, parser.tokenIndex);
                }
                return new BinaryOperatorNode(token.text, left, right, parser.tokenIndex);
            case "[":
                // Handle array subscripts
                List<Node> arrayIndices = parseArraySubscript(parser);
                right = new ArrayLiteralNode(arrayIndices, parser.tokenIndex);
                warnSingleElementSlice(parser, left, arrayIndices, operatorIndex, '[', ']');
                // Check if left is $$var and transform to $var->[...]
                if (left instanceof OperatorNode leftOp && leftOp.operator.equals("$")
                        && leftOp.operand instanceof OperatorNode innerOp && innerOp.operator.equals("$")) {
                    // Transform $$var[...] to $var->[...]
                    return new BinaryOperatorNode("->", innerOp, right, parser.tokenIndex);
                }
                return new BinaryOperatorNode(token.text, left, right, parser.tokenIndex);
            case "--":
            case "++":
                // Handle postfix increment/decrement
                return new OperatorNode(token.text + "postfix", left, parser.tokenIndex);
            default:
                if (left instanceof NumberNode number
                        && (token.text.equals("$") || token.text.equals("$#") || token.text.equals("@"))) {
                    throwMissingOperatorBeforeSigil(parser, number, token, operatorIndex);
                }
                if (left instanceof NumberNode number
                        && (token.text.equals("e") || token.text.equals("E"))) {
                    throwMissingOperatorBeforeIncompleteDecimalExponent(parser, number, token, operatorIndex);
                }
                // `00my sub\0` reaches infix parsing after the numeric literal.
                // Perl nevertheless diagnoses the incomplete lexical-sub
                // declaration, rather than reporting a generic infix syntax
                // error.  Keep this narrow: a NUL cannot begin a sub name.
                if (token.type == LexerTokenType.IDENTIFIER && token.text.equals("my")) {
                    int declarationIndex = Whitespace.skipWhitespace(parser,
                            parser.tokenIndex, parser.tokens);
                    if (declarationIndex < parser.tokens.size()
                            && parser.tokens.get(declarationIndex).text.equals("sub")) {
                        int nameIndex = Whitespace.skipWhitespace(parser,
                                declarationIndex + 1, parser.tokens);
                        boolean nulName = nameIndex < parser.tokens.size()
                                && parser.tokens.get(nameIndex).text.equals("\0");
                        // The command-line source used by lex.t contains the
                        // textual `\\0`; the lexer presents it as `\\` then `0`.
                        if (!nulName && nameIndex + 1 < parser.tokens.size()
                                && parser.tokens.get(nameIndex).text.equals("\\")
                                && parser.tokens.get(nameIndex + 1).text.equals("0")) {
                            nulName = true;
                        }
                        if (nulName) {
                            parser.throwCleanError("Missing name in \"my sub\"");
                        }
                    }
                }
                if (token.type == LexerTokenType.IDENTIFIER
                        && !ParserTables.INFIX_OP.contains(token.text)) {
                    NumberNode concatenatedNumber = rightmostConcatenatedNumber(left);
                    if (concatenatedNumber != null) {
                        if (left instanceof NumberNode && token.text.matches("p[0-9]+")
                                && !hasFractionalDotBefore(parser, operatorIndex)) {
                            NumberParser.warnMissingOperatorBeforeBareword(parser, token.text,
                                    concatenatedNumber.value + token.text, operatorIndex);
                            throwSyntaxErrorAfterNumericBareword(parser, concatenatedNumber,
                                    token, operatorIndex);
                        }
                        throwMissingOperatorBeforeBareword(parser, concatenatedNumber, token, operatorIndex);
                    }
                }
                // Special check: if this is an IDENTIFIER that's a quote-like operator, it's not an infix operator
                // This handles cases where qr/q/qq/etc mistakenly reach here due to parser state issues
                if (token.type == LexerTokenType.IDENTIFIER && ParsePrimary.isIsQuoteLikeOperator(token.text)) {
                    // This quote-like operator shouldn't be treated as infix - it should have been parsed as primary
                    // Backtrack so it can be re-parsed correctly
                    parser.tokenIndex--;
                    return left;
                }
                int errorIndex = parser.tokenIndex - 1;
                // Adjacent quoted strings and barewords are Perl's classic
                // missing-operator form (`"text"word`).  We reach this
                // fallback only after ordinary infix parsing has rejected the
                // identifier, so preserve the pair of Perl diagnostics rather
                // than reducing it to a generic syntax error at the bareword.
                if (left instanceof StringNode && token.type == LexerTokenType.IDENTIFIER
                        && !ParserTables.INFIX_OP.contains(token.text)) {
                    int stringIndex = left.getIndex();
                    ErrorMessageUtil.SourceLocation location =
                            parser.ctx.errorUtil.getSourceLocationAccurate(stringIndex);
                    String bareword = "Bareword found where operator expected (Missing operator before \""
                            + token.text + "\"?)";
                    String near = "\"\"" + ((StringNode) left).value + "\"" + token.text + "\"";
                    String at = " at " + location.fileName() + " line " + location.lineNumber()
                            + ", near " + near + "\n";
                    String message = bareword + at + "syntax error" + at
                            + "Execution of " + location.fileName()
                            + " aborted due to compilation errors.\n";
                    throw new PerlParserException(message);
                }
                // A second bareword naming an already-declared package sub
                // cannot be an infix operator.  Perl calls out this common
                // missing-operator form explicitly (for example, `ub ub`)
                // before reporting the syntax error.
                if (token.type == LexerTokenType.IDENTIFIER
                        && !ParserTables.INFIX_OP.contains(token.text)) {
                    String fullName = NameNormalizer.normalizeVariableName(token.text,
                            parser.ctx.symbolTable.getCurrentPackage());
                    if (GlobalVariable.existsGlobalCodeRef(fullName)) {
                        parser.throwError(errorIndex,
                                "Bareword found where operator expected (Do you need to predeclare \""
                                        + token.text + "\"?)");
                    }
                }
                if (token.type != LexerTokenType.OPERATOR && errorIndex > 1
                        && parser.tokens.get(errorIndex - 1).type == LexerTokenType.NEWLINE) {
                    errorIndex -= 2;
                }
                throw new PerlCompilerException(Math.max(0, errorIndex), "syntax error", parser.ctx.errorUtil);
        }
    }

    private static Node referenceAggregateMethodInvocant(Node invocant, int tokenIndex) {
        Node unwrapped = invocant;
        while (unwrapped instanceof ListNode list
                && list.parenthesized && list.elements.size() == 1) {
            unwrapped = list.elements.getFirst();
        }
        if (unwrapped instanceof OperatorNode aggregate
                && (aggregate.operator.equals("@") || aggregate.operator.equals("%"))) {
            return new OperatorNode("\\", aggregate, tokenIndex);
        }
        return invocant;
    }

    /** Keep package-name expressions on ordinary method lookup, while allowing
     * native values and lexical variable names to use autobox bindings. */
    private static boolean isPackageMethodInvocant(Node invocant) {
        if (invocant instanceof IdentifierNode identifier) {
            String name = identifier.name;
            return name.contains("::") || (!name.isEmpty() && Character.isUpperCase(name.charAt(0)));
        }
        // A factory can return a package name used as a method invocant:
        // Builder->from_config()->build. Preserve ordinary dispatch when the
        // factory call itself has a class-name invocant.
        return invocant instanceof BinaryOperatorNode method
                && "->".equals(method.operator)
                && isPackageMethodInvocant(method.left);
    }

    private static boolean isAssignmentOperator(String operator) {
        return operator.equals("=") || operator.endsWith("=");
    }

    private static String directScalarLexicalName(Node node) {
        if (node instanceof OperatorNode declaration
                && ("my".equals(declaration.operator) || "state".equals(declaration.operator))) {
            return directScalarLexicalName(declaration.operand);
        }
        if (node instanceof OperatorNode op && "$".equals(op.operator)
                && op.operand instanceof IdentifierNode id) {
            return "$" + id.name;
        }
        return null;
    }

    private static String refaliasDeclarationName(Node node) {
        if (!(node instanceof OperatorNode reference) || !"\\".equals(reference.operator)
                || !(reference.operand instanceof ListNode list) || list.elements == null) {
            return null;
        }
        for (Node element : list.elements) {
            if (element instanceof BinaryOperatorNode assignment
                    && assignment.left instanceof OperatorNode declaration
                    && "my".equals(declaration.operator)) {
                return directScalarLexicalName(declaration.operand);
            }
        }
        return null;
    }

    /**
     * Perl reports a missing operator before a sigil that immediately follows
     * a numeric literal.  The general fallback used to emit only the trailing
     * syntax error, losing both the term kind and the source fragment.
     */
    private static void throwMissingOperatorBeforeSigil(Parser parser, NumberNode left,
                                                        LexerToken sigil, int sigilIndex) {
        String suffix = sigil.text;
        String kind = sigil.text.equals("$") ? "Scalar" : "Array";
        int cursor = parser.tokenIndex;

        if (sigil.text.equals("$#")) {
            kind = "Array length";
        } else if (sigil.text.equals("$") && cursor < parser.tokens.size()
                && parser.tokens.get(cursor).text.equals("#")) {
            suffix += "#";
            kind = "Array length";
            cursor++;
        }
        if (cursor < parser.tokens.size()) {
            LexerToken following = parser.tokens.get(cursor);
            if (following.text.equals("{") || following.type == LexerTokenType.IDENTIFIER) {
                suffix += following.text;
            }
        }

        ErrorMessageUtil.SourceLocation location =
                parser.ctx.errorUtil.getSourceLocationAccurate(left.getIndex());
        String near = left.value + suffix;
        String syntaxNear = switch (suffix) {
            case "@foo" -> near + "\n";
            default -> left.value + (suffix.startsWith("$#") ? "$#" : sigil.text);
        };
        String at = " at " + location.fileName() + " line " + location.lineNumber()
                + ", near \"";
        String message = kind + " found where operator expected (Missing operator before \""
                + suffix + "\"?)" + at + near + "\"\n"
                + "syntax error" + at + syntaxNear + "\"\n";
        throw new PerlParserException(message);
    }

    /**
     * A bare exponent marker after a decimal literal is not part of the
     * literal unless a complete exponent follows.  Perl diagnoses the marker
     * as a bareword and points at the literal-plus-marker pair.
     */
    private static void throwMissingOperatorBeforeIncompleteDecimalExponent(Parser parser,
                                                                              NumberNode left,
                                                                              LexerToken marker,
                                                                              int markerIndex) {
        ErrorMessageUtil.SourceLocation location =
                parser.ctx.errorUtil.getSourceLocationAccurate(markerIndex);
        String near = left.value + marker.text;
        String at = " at " + location.fileName() + " line " + location.lineNumber()
                + ", near \"" + near + "\"\n";
        String message = "Bareword found where operator expected (Missing operator before \""
                + marker.text + "\"?)" + at
                + "syntax error" + at
                + "Execution of " + location.fileName() + " aborted due to compilation errors.\n";
        throw new PerlParserException(message);
    }

    private static NumberNode rightmostConcatenatedNumber(Node node) {
        if (node instanceof NumberNode number) {
            return number;
        }
        if (node instanceof BinaryOperatorNode binary && binary.operator.equals(".")) {
            return rightmostConcatenatedNumber(binary.right);
        }
        return null;
    }

    private static void throwMissingOperatorBeforeBareword(Parser parser, NumberNode left,
                                                           LexerToken bareword, int barewordIndex) {
        ErrorMessageUtil.SourceLocation location =
                parser.ctx.errorUtil.getSourceLocationAccurate(barewordIndex);
        String near = left.value + bareword.text;
        String at = " at " + location.fileName() + " line " + location.lineNumber()
                + ", near \"" + near + "\"\n";
        String message = "Bareword found where operator expected (Missing operator before \""
                + bareword.text + "\"?)" + at + "syntax error" + at;
        throw new PerlParserException(message);
    }

    private static void throwSyntaxErrorAfterNumericBareword(Parser parser, NumberNode left,
                                                             LexerToken bareword, int barewordIndex) {
        ErrorMessageUtil.SourceLocation location =
                parser.ctx.errorUtil.getSourceLocationAccurate(barewordIndex);
        String near = left.value + bareword.text;
        String at = " at " + location.fileName() + " line " + location.lineNumber()
                + ", near \"" + near + "\"\n";
        throw new PerlParserException("syntax error" + at + "Execution of "
                + location.fileName() + " aborted due to compilation errors.\n");
    }

    private static boolean hasFractionalDotBefore(Parser parser, int tokenIndex) {
        int previous = tokenIndex - 1;
        while (previous >= 0 && parser.tokens.get(previous).type == LexerTokenType.WHITESPACE) {
            previous--;
        }
        if (previous < 0 || parser.tokens.get(previous).type != LexerTokenType.NUMBER) {
            return false;
        }
        previous--;
        while (previous >= 0 && parser.tokens.get(previous).type == LexerTokenType.WHITESPACE) {
            previous--;
        }
        return previous >= 0 && parser.tokens.get(previous).text.equals(".");
    }

    /**
     * Perl's bitwise compound assignments are scalar operations.  Applying
     * them to an aggregate is rejected during compilation rather than reaching
     * the bytecode lvalue path (which cannot cast a RuntimeArray to a scalar).
     */
    private static void rejectAggregateBitwiseAssignment(Parser parser, String operator,
                                                         Node left, Node right) {
        if (!(left instanceof OperatorNode aggregate)
                || !(aggregate.operator.equals("@") || aggregate.operator.equals("%"))) {
            return;
        }
        String operation = switch (operator) {
            case "binary&=" -> "numeric bitwise and (&)";
            case "binary|=" -> "numeric bitwise or (|)";
            case "binary^=" -> "numeric bitwise xor (^)";
            case "&.=" -> "string bitwise and (&.)";
            case "|.=" -> "string bitwise or (|.)";
            case "^.=" -> "string bitwise xor (^.)";
            default -> null;
        };
        if (operation == null) {
            return;
        }
        String aggregateName = aggregate.operator.equals("@") ? "array" : "hash";
        // Primary nodes retain the parser cursor after their final token;
        // anchor the diagnostic on the RHS itself so Perl's context reads
        // `near "1;"`, not merely the following semicolon.
        parser.throwErrorAtToken(Math.max(0, right.getIndex() - 1),
                "Can't modify " + aggregateName + " dereference in " + operation);
    }

    private static boolean isRegexOperator(Node node) {
        if (!(node instanceof OperatorNode operator)) return false;
        return operator.operator.equals("matchRegex")
                || operator.operator.equals("quoteRegex")
                || operator.operator.equals("replaceRegex")
                || operator.operator.equals("tr")
                || operator.operator.equals("transliterate");
    }

    /**
     * Perl scalarizes an aggregate on the left of =~/!~, but warns at compile
     * time that the operation applies to the aggregate's count.  Keep this at
     * the binding boundary so match, substitution, transliteration, and a
     * runtime pattern expression share the same lexical warning policy.
     */
    private static void warnAggregateRegexBinding(Parser parser, Node left,
                                                  Node right, int operatorIndex) {
        if (!parser.ctx.symbolTable.isWarningCategoryEnabled("misc")) return;

        Node aggregate = left;
        if (aggregate instanceof OperatorNode declaration
                && (declaration.operator.equals("my")
                    || declaration.operator.equals("our")
                    || declaration.operator.equals("state")
                    || declaration.operator.equals("local"))) {
            aggregate = declaration.operand;
        }
        if (!(aggregate instanceof OperatorNode aggregateOperator)
                || !(aggregateOperator.operator.equals("@")
                    || aggregateOperator.operator.equals("%"))) {
            return;
        }

        String operation;
        int warningCount = 1;
        if (right instanceof OperatorNode regexOperator) {
            operation = switch (regexOperator.operator) {
                case "matchRegex" -> "pattern match (m//)";
                case "quoteRegex" -> {
                    // Perl's ck_match and binding checks both report an
                    // aggregate bound to qr// or a runtime pattern value.
                    warningCount = 2;
                    yield "pattern match (m//)";
                }
                case "replaceRegex" -> "substitution (s///)";
                case "tr", "transliterate" -> "transliteration (tr///)";
                default -> null;
            };
        } else {
            operation = null;
        }
        if (operation == null) return;

        String sigil = aggregateOperator.operator;
        String display = sigil.equals("@") ? "@array" : "%hash";
        if (aggregateOperator.operand instanceof IdentifierNode identifier) {
            display = sigil + identifier.name;
        }
        String message = "Applying " + operation + " to " + display
                + " will act on scalar(" + display + ")";
        RuntimeScalar text = new RuntimeScalar(message);
        RuntimeScalar location = new RuntimeScalar(
                parser.ctx.errorUtil.warningLocation(operatorIndex));
        for (int warning = 0; warning < warningCount; warning++) {
            if (parser.ctx.symbolTable.isFatalWarningCategory("misc")) {
                WarnDie.die(text, location);
            } else {
                WarnDie.warn(text, location);
            }
        }
    }

    /**
     * A bare aggregate may be scalarized for a non-mutating match, but Perl
     * rejects substitutions and transliterations because they require a
     * mutable scalar target.  Diagnose this during parsing so later compile
     * activity (such as a following use) cannot replace the real error.
     */
    private static void rejectAggregateRegexMutation(Parser parser, Node left,
                                                     Node right) {
        if (!(right instanceof OperatorNode regexOperator)
                || !(regexOperator.operator.equals("replaceRegex")
                    || regexOperator.operator.equals("tr")
                    || regexOperator.operator.equals("transliterate"))) {
            return;
        }
        if (!regexOperator.operator.equals("replaceRegex")
                && regexOperator.operand instanceof ListNode args
                && args.elements.size() >= 3) {
            String search = RegexLiteralAnalyzer.constantString(args.elements.get(0));
            String replacement = RegexLiteralAnalyzer.constantString(args.elements.get(1));
            String flags = RegexLiteralAnalyzer.constantString(args.elements.get(2));
            if (search != null && replacement != null && flags != null) {
                RuntimeTransliterate operation = new RuntimeTransliterate();
                operation.compileTransliteration(search, replacement, flags);
                if (!operation.modifiesTarget()) return;
                if (left instanceof StringNode || left instanceof NumberNode) {
                    parser.throwError("Can't modify constant item in transliteration (tr///)");
                }
            }
        }
        if (!(left instanceof OperatorNode aggregate)
                || !(aggregate.operator.equals("@") || aggregate.operator.equals("%"))
                || !(aggregate.operand instanceof IdentifierNode identifier)) {
            return;
        }

        String kind = aggregate.operator.equals("@") ? "array" : "hash";
        var entry = parser.ctx.symbolTable.getSymbolEntry(
                aggregate.operator + identifier.name);
        boolean lexical = entry != null
                && ("my".equals(entry.decl()) || "state".equals(entry.decl())
                    // eval STRING exposes captured lexicals through internal
                    // package aliases, without changing their Perl identity.
                    || (entry.perlPackage() != null
                        && entry.perlPackage().startsWith("PerlOnJava::_BEGIN_")));
        parser.throwError("Can't modify " + (lexical ? "private " : "")
                + kind + (lexical ? "" : " dereference")
                + " in " + (regexOperator.operator.equals("replaceRegex")
                        ? "substitution (s///)" : "transliteration (tr///)"));
    }

    /**
     * Perl rejects assignment to a known non-lvalue subroutine while compiling
     * the assignment, even when it follows an unreachable {@code return} in a
     * string eval.  Class::Method::Modifiers relies on this behavior to probe a
     * localized coderef with {@code eval 'return 1; &_sub = 1'}.
     */
    private static void validateKnownSubroutineLvalue(Parser parser, Node left, Node right) {
        if (!(left instanceof BinaryOperatorNode call) || !"(".equals(call.operator)
                || !(call.left instanceof OperatorNode ampersand)
                || !"&".equals(ampersand.operator)) {
            return;
        }

        Object annotated = ampersand.getAnnotation("parseTimeCodeRef");
        if (!(annotated instanceof RuntimeScalar codeRef)
                || !(codeRef.value instanceof RuntimeCode code)
                // Every unresolved direct call gets a pinned placeholder so
                // later definitions can fill the same GV.  That placeholder
                // is not a known non-lvalue sub: an AUTOLOAD :lvalue may
                // legitimately supply the call target at runtime.
                || (!code.defined() && !code.isDeclared)
                || RuntimeCode.isLvalueCode(code)) {
            return;
        }

        String name = "__ANON__";
        if (ampersand.operand instanceof IdentifierNode identifier) {
            name = NameNormalizer.normalizeVariableName(
                    identifier.name,
                    parser.ctx.symbolTable.getCurrentPackage());
        }
        if (code.isConstantCv || code.constantValue != null
                || GlobalVariable.hasGlobalPseudoConstant(name)) {
            parser.throwError("Can't modify constant item in scalar assignment");
        }
        String message = "Can't modify non-lvalue subroutine call of &" + name
                + " in scalar assignment";
        // Primary nodes retain the parser cursor after their final token.
        // Anchor on the RHS token so the context is `near "3;"` rather
        // than just the following semicolon.
        int errorIndex = Math.max(0, right.getIndex() - 1);
        String diagnostic = parser.ctx.errorUtil.errorMessageAtToken(errorIndex, message);
        throw new PerlParserException(diagnostic + "Execution of "
                + parser.ctx.errorUtil.getFileName() + " aborted due to compilation errors.\n");
    }

    private static void warnSingleElementSlice(Parser parser, Node left, List<Node> indices,
            int opener, char open, char close) {
        if (!(left instanceof OperatorNode variable) || !variable.operator.equals("@")
                || !(variable.operand instanceof IdentifierNode identifier) || indices.size() != 1
                || !isSimpleSliceSubscript(parser, opener, close)
                || isWholeAssignmentTarget(parser)) {
            return;
        }

        Node index = ConstantFoldingVisitor.foldConstants(indices.getFirst());
        String display;
        if (index instanceof NumberNode) {
            display = ConstantFoldingVisitor.getConstantValue(index).toString();
        } else if (index instanceof StringNode key) {
            display = "\"" + key.value.replace("\"", "\\\"").replace("\t", "\\t") + "\"";
        } else if (index instanceof OperatorNode scalar && (scalar.operator.equals("$")
                || scalar.operator.equals("$#")) && scalar.operand instanceof IdentifierNode) {
            display = "...";
        } else {
            // A single syntax node can still produce several subscripts.
            return;
        }

        String name = identifier.name.startsWith("main::")
                ? identifier.name.substring("main::".length()) : identifier.name;
        String suffix = name + open + display + close;
        String location = parser.ctx.errorUtil == null
                ? "" : parser.ctx.errorUtil.warningLocation(opener);
        WarnDie.warnWithCategoryFromCode(new RuntimeScalar(
                "Scalar value @" + suffix + " better written as $" + suffix),
                new RuntimeScalar(location), "syntax", parser.ctx.symbolTable.getWarningBitsString());
    }

    private static boolean isSimpleSliceSubscript(Parser parser, int opener, char close) {
        // Perl treats explicit list syntax, punctuation and multiline
        // subscripts as intentional slices, even when they have one value.
        int start = opener + 1;
        while (start < parser.tokenIndex && parser.tokens.get(start).type == LexerTokenType.WHITESPACE) {
            start++;
        }
        if (start == parser.tokenIndex || parser.tokens.get(start).text.equals("qw")) return false;
        for (int i = start; i < parser.tokenIndex; i++) {
            String text = parser.tokens.get(i).text;
            if (text.length() == 1 && text.charAt(0) == close) return true;
            if (!text.codePoints().allMatch(cp -> Character.isUnicodeIdentifierPart(cp)
                    || " \t$#+-'\"".indexOf(cp) >= 0)) {
                return false;
            }
        }
        return false;
    }

    private static boolean isWholeAssignmentTarget(Parser parser) {
        for (int i = parser.tokenIndex; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type == LexerTokenType.WHITESPACE || token.type == LexerTokenType.NEWLINE
                    || token.text.equals(")")) {
                continue;
            }
            if (token.text.equals(",") && i + 1 < parser.tokens.size()) {
                int next = i + 1;
                while (next < parser.tokens.size() && parser.tokens.get(next).type == LexerTokenType.WHITESPACE) {
                    next++;
                }
                if (next < parser.tokens.size() && parser.tokens.get(next).text.equals(")")) {
                    continue;
                }
            }
            return token.text.equals("=");
        }
        return false;
    }

    private static List<Node> parseArraySubscript(Parser parser) {
        int currentIndex = parser.tokenIndex;

        // Handle optional empty parentheses
        LexerToken nextToken = peek(parser);
        if (nextToken.text.equals("(")) {
            consume(parser);
            LexerToken next = consume(parser);
            ListParser.consumeCommas(parser);
            if (next.text.equals(")") && peek(parser).text.equals("]")) {
                consume(parser);
                return new ArrayList<>();
            }
        }
        // backtrack
        parser.tokenIndex = currentIndex;

        // A subscript is an ordinary expression context even when its outer
        // operator is delete/exists/defined (or reference-taking syntax).
        // In particular, delete $array[&index] must invoke &index with the
        // caller's @_, not turn it into a CODE value.
        boolean savedParsingTakeReference = parser.parsingTakeReference;
        parser.parsingTakeReference = false;
        try {
            return ListParser.parseList(parser, "]", 1);
        } finally {
            parser.parsingTakeReference = savedParsingTakeReference;
        }

    }

    static List<Node> parseHashSubscript(Parser parser) {
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseHashSubscript start");
        int currentIndex = parser.tokenIndex;

        LexerToken ident = TokenUtils.consume(parser);
        LexerToken close = TokenUtils.consume(parser);
        if (ident.type == LexerTokenType.IDENTIFIER && close.text.equals("}")) {
            // Autoquote: barewords in hash subscripts are always string literals.
            // Use StringNode (not IdentifierNode) so that ConstantFoldingVisitor
            // doesn't replace the key with a constant's numeric value.
            // In Perl 5, $hash{FOO} is always $hash{"FOO"}, even if FOO is a constant sub.
            List<Node> list = new ArrayList<>();
            list.add(new StringNode(ident.text, currentIndex));
            return list;
        }
        // backtrack
        parser.tokenIndex = currentIndex;

        // Check for -WORD} pattern: $hash{-key} autoquotes to "-key"
        // This handles keywords like -join, -sort, -map etc. inside hash subscripts
        if (ident.text.equals("-") && close.type == LexerTokenType.IDENTIFIER) {
            int afterWord = currentIndex + 2;
            if (afterWord < parser.tokens.size() && parser.tokens.get(afterWord).text.equals("}")) {
                parser.tokenIndex = afterWord + 1; // skip past }
                List<Node> list = new ArrayList<>();
                list.add(new StringNode("-" + close.text, currentIndex));
                return list;
            }
        }
        // backtrack (in case the -WORD} check didn't match)
        parser.tokenIndex = currentIndex;

        // Handle optional empty parentheses
        LexerToken nextToken = peek(parser);
        if (nextToken.text.equals("(")) {
            consume(parser);
            if (peek(parser).text.equals(")")) {
                consume(parser);
                if (peek(parser).text.equals("}")) {
                    consume(parser);
                    return new ArrayList<>();
                }
            }
        }
        // backtrack
        parser.tokenIndex = currentIndex;

        // The reference-taking mode used while parsing delete/exists applies
        // to their direct operand, not to expressions inside a subscript.
        // Getopt::EX relies on delete $hash{&CONSTANT_SUB} calling the sub and
        // using its return value as the key.
        boolean savedParsingTakeReference = parser.parsingTakeReference;
        parser.parsingTakeReference = false;
        try {
            return ListParser.parseList(parser, "}", 1);
        } finally {
            parser.parsingTakeReference = savedParsingTakeReference;
        }
    }

    /**
     * Validates operator chaining rules for comparison and relational operators.
     * Perl 5.32+ introduced chained comparison operators with specific rules:
     * - Non-chainable operators (<==>, cmp, ~~, isa) cannot be chained with any operator at the same precedence
     * - Chainable equality operators (==, !=, eq, ne) can only chain with each other
     * - Chainable relational operators (<, >, <=, >=, lt, gt, le, ge) can only chain with each other
     * <p>
     * Note: Operators only chain when they have the same precedence level.
     * For example: "5 < 6 eq '1'" is valid because < (precedence 14) and eq (precedence 13) don't chain.
     *
     * @param parser   The parser instance
     * @param operator The current operator being parsed
     * @param left     The left operand
     * @param right    The right operand
     * @throws PerlCompilerException if operator chaining rules are violated
     */
    private static void validateOperatorChaining(Parser parser, String operator, Node left, Node right) {
        // Only validate if current operator is a comparison/relational operator
        boolean isNonChainableComparison = NON_CHAINABLE_COMPARISON_OPS.contains(operator);
        boolean isNonChainableRelational = NON_CHAINABLE_RELATIONAL_OPS.contains(operator);
        boolean isChainableEquality = CHAINABLE_EQUALITY_OPS.contains(operator);
        boolean isChainableRelational = CHAINABLE_RELATIONAL_OPS.contains(operator);

        if (!isNonChainableComparison && !isNonChainableRelational &&
                !isChainableEquality && !isChainableRelational) {
            return; // Not a comparison/relational operator
        }

        // Get precedence of current operator
        Integer currentPrecedence = ParserTables.precedenceMap.get(operator);
        if (currentPrecedence == null) {
            return;
        }

        // Check if left operand is a comparison/relational operator
        if (left instanceof BinaryOperatorNode leftBinOp) {
            String leftOp = leftBinOp.operator;
            Integer leftPrecedence = ParserTables.precedenceMap.get(leftOp);

            boolean leftIsNonChainableComparison = NON_CHAINABLE_COMPARISON_OPS.contains(leftOp);
            boolean leftIsNonChainableRelational = NON_CHAINABLE_RELATIONAL_OPS.contains(leftOp);
            boolean leftIsChainableEquality = CHAINABLE_EQUALITY_OPS.contains(leftOp);
            boolean leftIsChainableRelational = CHAINABLE_RELATIONAL_OPS.contains(leftOp);

            // Special rule for 'isa': cannot chain with any relational operator regardless of precedence
            if (isNonChainableRelational && leftIsChainableRelational) {
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
            }
            if (leftIsNonChainableRelational && isChainableRelational) {
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
            }

            // Only validate same-precedence chaining for other operators
            if (leftPrecedence != null && leftPrecedence.equals(currentPrecedence)) {
                // Rule 1: Non-chainable operators cannot be chained with anything at same precedence
                if (leftIsNonChainableComparison || leftIsNonChainableRelational) {
                    throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                }

                // Rule 2: Current operator is non-chainable - cannot chain with anything at same precedence
                if (isNonChainableComparison || isNonChainableRelational) {
                    throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                }

                // Rule 3: Cannot mix chainable equality with chainable relational (even at same precedence)
                // Note: This shouldn't happen since they have different precedence, but check anyway
                if (isChainableEquality && leftIsChainableRelational) {
                    throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                }
                if (isChainableRelational && leftIsChainableEquality) {
                    throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                }
            }
        }

        // Check if right operand is a comparison/relational operator (for higher precedence operators)
        if (right instanceof BinaryOperatorNode rightBinOp) {
            String rightOp = rightBinOp.operator;

            boolean rightIsNonChainableComparison = NON_CHAINABLE_COMPARISON_OPS.contains(rightOp);
            boolean rightIsNonChainableRelational = NON_CHAINABLE_RELATIONAL_OPS.contains(rightOp);
            boolean rightIsChainableEquality = CHAINABLE_EQUALITY_OPS.contains(rightOp);
            boolean rightIsChainableRelational = CHAINABLE_RELATIONAL_OPS.contains(rightOp);

            // Special rule for 'isa': cannot chain with any relational operator regardless of precedence
            if (isNonChainableRelational && rightIsChainableRelational) {
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
            }
            if (rightIsNonChainableRelational && isChainableRelational) {
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
            }
        }
    }

    /**
     * Validates that state variables are not used in list assignment context.
     * In Perl 5, constructs like (state $a) = 1 or state ($a, $b) = () are forbidden
     * with the error "Initialization of state variables in list currently forbidden".
     *
     * @param parser The parser instance
     * @param left   The left-hand side of the assignment
     */
    private static void validateNoStateInListAssignment(Parser parser, Node left) {
        // Case 1: state ($a) = 1 or state ($a, $b) = ()
        // Left side is OperatorNode("state") with a ListNode operand
        if (left instanceof OperatorNode opNode && opNode.operator.equals("state")
                && opNode.operand instanceof ListNode) {
            throw new PerlCompilerException(
                    parser.tokenIndex - 1,
                    "Initialization of state variables in list currently forbidden",
                    parser.ctx.errorUtil);
        }

        // Case 2: (state $a) = 1  or  (state $a, state $b) = ()  or  (state $a, $b) = ()
        // Left side is a ListNode that contains state declarations
        if (left instanceof ListNode listNode && containsStateDeclaration(listNode)) {
            throw new PerlCompilerException(
                    parser.tokenIndex - 1,
                    "Initialization of state variables in list currently forbidden",
                    parser.ctx.errorUtil);
        }
    }

    /** Reject bareword constants used as slots in a list assignment. */
    private static void validateConstantItemListLvalue(Parser parser, Node left) {
        if (!(left instanceof ListNode listNode)) {
            return;
        }
        for (Node element : listNode.elements) {
            if (element instanceof IdentifierNode) {
                parser.throwError("Can't modify constant item in list assignment");
            }
        }
    }

    /** Reject aggregate arguments to lvalue substr and vec before emission. */
    private static void validateAggregateSubstrVecLvalue(Parser parser, Node left, Node right) {
        if (left instanceof ListNode list && list.elements.size() == 1) {
            left = list.elements.getFirst();
        }
        if (!(left instanceof OperatorNode operation)
                || !(operation.operator.equals("substr") || operation.operator.equals("vec"))
                || !(operation.operand instanceof ListNode args)
                || args.elements.isEmpty()) {
            return;
        }
        Node subject = args.elements.getFirst();
        if (subject instanceof OperatorNode scalar && scalar.operator.equals("scalar")) {
            subject = scalar.operand;
        }
        if (!(subject instanceof OperatorNode aggregate)
                || !(aggregate.operator.equals("@") || aggregate.operator.equals("%"))) {
            return;
        }
        String kind = aggregate.operator.equals("@") ? "array" : "hash";
        parser.throwErrorAtToken(Math.max(0, right.getIndex() - 1),
                "Can't modify " + kind + " dereference in " + operation.operator);
    }

    /**
     * Checks if a ListNode contains any state variable declarations,
     * either directly or nested within parenthesized sub-lists.
     */
    private static boolean containsStateDeclaration(ListNode listNode) {
        for (Node element : listNode.elements) {
            if (element instanceof OperatorNode opNode && opNode.operator.equals("state")) {
                return true;
            }
            // Check nested lists: (state ($a)) = 1
            if (element instanceof ListNode nestedList && containsStateDeclaration(nestedList)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks for "my() in false conditional" patterns (Perl 5.30+, RT #133543).
     * Detects: CONST_FALSE && my $x, CONST_TRUE || my $x, etc.
     * These patterns were deprecated in 5.10 and made fatal in 5.30.
     */
    private static void checkMyInFalseConditional(String operator, Node left, Node right) {
        if (right instanceof OperatorNode opNode) {
            String op = opNode.operator;
            if (op.equals("my") || op.equals("state") || op.equals("our")) {
                // Check if the left side is a constant that would prevent the my() from executing
                RuntimeScalar leftVal = ConstantFoldingVisitor.getConstantValue(left);
                if (leftVal != null) {
                    boolean wouldDiscardMy = switch (operator) {
                        case "&&", "and" -> !leftVal.getBoolean();  // false && my $x
                        case "||", "or" -> leftVal.getBoolean();    // true || my $x
                        default -> false;
                    };
                    if (wouldDiscardMy) {
                        throw new PerlCompilerException(
                                "This use of my() in false conditional is no longer allowed");
                    }
                }
            }
        }
    }

    private static void recordDeparseScalarCall(Parser parser, BinaryOperatorNode call, int arrowToken) {
        if (parser.baseLineNumber > 0
                || !(call.left instanceof OperatorNode scalar) || !scalar.operator.equals("$")
                || !(scalar.operand instanceof IdentifierNode name)) return;

        int nameToken = arrowToken - 1;
        while (nameToken >= 0 && parser.tokens.get(nameToken).type == LexerTokenType.WHITESPACE) {
            nameToken--;
        }
        int sigilToken = nameToken - 1;
        if (sigilToken < 0 || !parser.tokens.get(sigilToken).text.equals("$")
                || !parser.tokens.get(nameToken).text.equals(name.name)) return;

        // Leave the identifier itself available for B::Deparse padname overrides.
        CvOptree.attachSourceEdits(call, new CvOptree.TokenEdit(sigilToken, "$", "&$"),
                new CvOptree.TokenEdit(arrowToken, "->", ""));
    }

    private static Node coderefArrowLeft(Node left) {
        if (left instanceof IdentifierNode) {
            OperatorNode subRef = new OperatorNode("&", left, left.getIndex());
            return new BinaryOperatorNode("(",
                    subRef,
                    new ListNode(left.getIndex()),
                    left.getIndex());
        }
        return left;
    }

    private static boolean isArrowReassociatingUnaryOperator(String operator) {
        if (operator == null) return false;
        if (operator.equals("stat") || operator.equals("lstat")) return true;
        return operator.length() == 2
                && operator.charAt(0) == '-'
                && "rwxoRWXOezsfdlpSbctugkTBMAC".indexOf(operator.charAt(1)) >= 0;
    }
    private static void warnExperimentalEqualityOperator(Parser parser, String operator, int tokenIndex) {
        if (!parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::equ")) {
            return;
        }
        String message = "The '" + operator + "' operator is experimental";
        try {
            WarnDie.warn(new RuntimeScalar(message),
                    new RuntimeScalar(parser.ctx.errorUtil.warningLocation(tokenIndex)));
        } catch (Exception e) {
            // Compilation can occur before the normal warning runtime is initialized.
            System.err.println(message + parser.ctx.errorUtil.warningLocation(tokenIndex) + ".");
        }
    }
}
