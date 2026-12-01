package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.astnode.IdentifierNode;
import org.perlonjava.frontend.astnode.AbstractNode;
import org.perlonjava.frontend.astnode.BinaryOperatorNode;
import org.perlonjava.frontend.astnode.BlockNode;
import org.perlonjava.frontend.astnode.IfNode;
import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.astnode.SubroutineNode;
import org.perlonjava.frontend.astnode.TernaryOperatorNode;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.List;

/**
 * FieldParser handles parsing of field declarations in Perl classes.
 * <p>
 * Syntax:
 * field $name;
 * field $name = default_value;
 * field $name :param;
 * field $name :param :reader;
 * field $name :param = default_value;
 * field @array_field;
 * field %hash_field;
 */
public class FieldParser {

    /**
     * Parses a field declaration and stores it as metadata.
     * Returns a comment node that will be replaced during class transformation.
     *
     * @param parser The parser instance
     * @return A comment node placeholder for the field
     */
    public static Node parseFieldDeclaration(Parser parser) {
        int index = parser.tokenIndex;
        // Object::Pad 0.66 also accepted the legacy `has` spelling for fields.
        LexerToken keyword = TokenUtils.peek(parser);
        if (!"field".equals(keyword.text) && !"has".equals(keyword.text)) {
            throw new PerlCompilerException(parser.tokenIndex,
                    "Expected 'field' or 'has' keyword", parser.ctx.errorUtil);
        }
        TokenUtils.consume(parser, LexerTokenType.IDENTIFIER, keyword.text);

        // Emit experimental warning for 'field' if warnings are enabled
        if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::class")) {
            try {
                WarnDie.warn(
                        new RuntimeScalar("field is experimental"),
                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(index))
                );
            } catch (Exception e) {
                // If warning system isn't initialized yet, fall back to System.err
                System.err.println("field is experimental" + parser.ctx.errorUtil.warningLocation(index) + ".");
            }
        }

        // Parse the field variable (sigil + name)
        LexerToken token = TokenUtils.peek(parser);

        // Check for sigil
        String sigil = null;
        if (token.type == LexerTokenType.OPERATOR) {
            if (token.text.equals("$") || token.text.equals("@") || token.text.equals("%")) {
                sigil = token.text;
                TokenUtils.consume(parser);
            } else {
                throw new PerlCompilerException(parser.tokenIndex,
                        "Expected field variable after 'field' keyword", parser.ctx.errorUtil);
            }
        } else {
            throw new PerlCompilerException(parser.tokenIndex,
                    "Expected field variable after 'field' keyword", parser.ctx.errorUtil);
        }

        // Parse field name
        token = TokenUtils.peek(parser);
        if (token.type != LexerTokenType.IDENTIFIER) {
            throw new PerlCompilerException(parser.tokenIndex,
                    "Expected field name after sigil", parser.ctx.errorUtil);
        }
        String fieldName = token.text;
        if ("$_".equals(sigil + fieldName)) {
            var location = parser.ctx.errorUtil.getSourceLocationAccurate(index);
            throw new PerlCompilerException("Can't use global $_ in \"field\" at "
                    + location.fileName() + " line " + location.lineNumber()
                    + ", near \"field $_\"\n");
        }
        TokenUtils.consume(parser);

        // Create a placeholder node with field information as annotations
        // This will be transformed when the class block is complete
        OperatorNode fieldPlaceholder = new OperatorNode("field",
                new IdentifierNode(fieldName, parser.tokenIndex), parser.tokenIndex);

        // Store field metadata as annotations
        fieldPlaceholder.setAnnotation("sigil", sigil);
        fieldPlaceholder.setAnnotation("name", fieldName);

        // Register field in symbol table with special "field:" prefix
        // This allows us to track fields separately from regular variables
        // and avoid shadowing issues
        String fieldSymbol = "field:" + fieldName;
        parser.ctx.symbolTable.addVariable(fieldSymbol, "field", fieldPlaceholder);

        // Also register with the sigil so the parse-time strict vars check
        // can find the field variable in later field default expressions
        // (e.g., field $two = $one + 1; needs to see $one)
        parser.ctx.symbolTable.addVariable(sigil + fieldName, "field", fieldPlaceholder);

        // Also register in global FieldRegistry for inheritance tracking
        String currentClass = parser.ctx.symbolTable.getCurrentPackage();
        fieldPlaceholder.setAnnotation("ownerClass", currentClass);
        FieldRegistry.registerField(currentClass, fieldName);

        // Parse attributes (optional)
        while (TokenUtils.peek(parser).text.equals(":")) {
            parseFieldAttribute(parser, fieldPlaceholder);
        }

        boolean hasBlockInitializer = false;

        // Object::Pad's experimental init_expr form evaluates a block when the
        // instance is constructed. Parse it with the same implicit receiver
        // and lexical field bindings as an ordinary field default.
        token = TokenUtils.peek(parser);
        if (token.type == LexerTokenType.OPERATOR && token.text.equals("{")) {
            hasBlockInitializer = true;
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
            int initializerScope = parser.ctx.symbolTable.enterScope();
            boolean wasInMethod = parser.isInMethod;
            boolean wasInFieldInitializer = parser.isInFieldInitializer;
            boolean wasParsingTakeReference = parser.parsingTakeReference;
            parser.isInMethod = true;
            parser.isInFieldInitializer = true;
            parser.parsingTakeReference = false;
            BlockNode initializer;
            try {
                initializer = ParseBlock.parseBlock(parser);
            } finally {
                parser.isInMethod = wasInMethod;
                parser.isInFieldInitializer = wasInFieldInitializer;
                parser.parsingTakeReference = wasParsingTakeReference;
                parser.ctx.symbolTable.exitScope(initializerScope);
            }
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
            initializer.setAnnotation("blockIsDoBlock", true);
            StatementCopline.markOpScopedBlock(initializer);
            markFieldInitializer(initializer);
            fieldPlaceholder.operand = initializer;
            fieldPlaceholder.setAnnotation("hasDefault", true);
            fieldPlaceholder.setAnnotation("defaultOperator", "=");
        }

        // Parse default value (optional)
        token = TokenUtils.peek(parser);
        if (!fieldPlaceholder.getBooleanAnnotation("hasDefault")
                && token.type == LexerTokenType.OPERATOR) {
            String operator = token.text;

            // Support different assignment operators:
            // = for standard assignment
            // //= for defined-or assignment (assign if undefined)
            // ||= for logical-or assignment (assign if false/empty)
            if (operator.equals("=") || operator.equals("//=") || operator.equals("||=")) {
                TokenUtils.consume(parser); // consume the operator

                // Initializers execute in the generated constructor.  Parse
                // them with its implicit receiver in scope so references to
                // earlier fields (for example `field $two = $one + 1`) become
                // accesses through $self rather than package globals.
                int initializerScope = parser.ctx.symbolTable.enterScope();
                boolean wasInMethod = parser.isInMethod;
                boolean wasInFieldInitializer = parser.isInFieldInitializer;
                parser.isInMethod = true;
                parser.isInFieldInitializer = true;
                Node defaultValue;
                try {
                    defaultValue = parser.parseExpression(parser.getPrecedence(","));
                } finally {
                    parser.isInMethod = wasInMethod;
                    parser.isInFieldInitializer = wasInFieldInitializer;
                    parser.ctx.symbolTable.exitScope(initializerScope);
                }
                if (defaultValue instanceof AbstractNode) {
                    // The class transformer moves this expression into a
                    // generated constructor.  Preserve its origin so goto
                    // analysis can distinguish internal do-block control
                    // flow from an outside entry into an expression block.
                    markFieldInitializer(defaultValue);
                }
                fieldPlaceholder.operand = defaultValue;
                fieldPlaceholder.setAnnotation("hasDefault", true);
                fieldPlaceholder.setAnnotation("defaultOperator", operator);
            }
        }

        // The initializer's closing brace also terminates this declaration;
        // Object::Pad permits the next field to follow without a semicolon.
        if (hasBlockInitializer) {
            if (TokenUtils.peek(parser).text.equals(";")) TokenUtils.consume(parser);
        } else {
            StatementResolver.parseStatementTerminator(parser);
        }

        // A unit class keeps its package context after `class Name;`, so its
        // fields are parsed as later top-level statements rather than elements
        // of a braced class block.  Keep the declarations for that class and
        // emit a replacement constructor.  The final declaration encountered
        // before runtime is therefore the constructor containing every field.
        if (parser.ctx.symbolTable.currentPackageIsClass() && !parser.isInClassBlock) {
            List<OperatorNode> fields = parser.unitClassFields.computeIfAbsent(
                    currentClass, ignored -> new java.util.ArrayList<>());
            fields.add(fieldPlaceholder);
            if (fieldPlaceholder.getAnnotation("attr:param") != null) {
                String parameterName = ClassTransformer.parameterName(fieldPlaceholder);
                if (FieldRegistry.getParameterNamesInHierarchy(currentClass).contains(parameterName)) {
                    throw PerlCompilerException.withSourceLocation(fieldPlaceholder.getIndex(),
                            "Cannot assign :param(" + parameterName + ") to field "
                                    + sigil + fieldName + " because that name is already in use",
                            parser.ctx.errorUtil);
                }
                FieldRegistry.registerParameterName(currentClass, parameterName);
            }
            FieldRegistry.registerGeneratedConstructor(currentClass);
            List<Node> adjustBlocks = parser.unitClassAdjustBlocks.getOrDefault(
                    currentClass, List.of());
            SubroutineNode constructor = ClassTransformer.generateUnitClassConstructor(
                    fields, currentClass, adjustBlocks);
            SubroutineParser.handleNamedSubWithFilter(parser, constructor.name, constructor.prototype,
                    constructor.attributes, (org.perlonjava.frontend.astnode.BlockNode) constructor.block,
                    true, null);
            for (SubroutineNode accessor : ClassTransformer.generateUnitClassFieldAccessors(
                    fieldPlaceholder, currentClass, parser)) {
                SubroutineParser.handleNamedSubWithFilter(parser, accessor.name, accessor.prototype,
                        accessor.attributes, (org.perlonjava.frontend.astnode.BlockNode) accessor.block,
                        true, null);
            }
            return constructor;
        }

        return fieldPlaceholder;
    }

    private static void markFieldInitializer(Node node) {
        if (node == null) return;
        if (node instanceof AbstractNode abstractNode) {
            abstractNode.setAnnotation("fieldInitializer", true);
        }
        if (node instanceof OperatorNode operatorNode) {
            markFieldInitializer(operatorNode.operand);
        } else if (node instanceof ListNode listNode) {
            for (Node child : listNode.elements) markFieldInitializer(child);
        } else if (node instanceof BinaryOperatorNode binaryNode) {
            markFieldInitializer(binaryNode.left);
            markFieldInitializer(binaryNode.right);
        } else if (node instanceof TernaryOperatorNode ternaryNode) {
            markFieldInitializer(ternaryNode.condition);
            markFieldInitializer(ternaryNode.trueExpr);
            markFieldInitializer(ternaryNode.falseExpr);
        } else if (node instanceof BlockNode blockNode) {
            for (Node child : blockNode.elements) markFieldInitializer(child);
        } else if (node instanceof IfNode ifNode) {
            markFieldInitializer(ifNode.condition);
            markFieldInitializer(ifNode.thenBranch);
            markFieldInitializer(ifNode.elseBranch);
        }
    }

    /**
     * Parses a field attribute like :param or :reader.
     *
     * @param parser    The parser instance
     * @param fieldNode The operator node with field annotations
     */
    private static void parseFieldAttribute(Parser parser, OperatorNode fieldNode) {
        // Consume ':'
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ":");

        // Get attribute name
        LexerToken token = TokenUtils.peek(parser);
        if (token.type != LexerTokenType.IDENTIFIER) {
            throw new PerlCompilerException(parser.tokenIndex,
                    "Expected attribute name after ':'", parser.ctx.errorUtil);
        }

        String attrName = token.text;
        TokenUtils.consume(parser);

        // Check for attribute value in parentheses
        String attrValue = "";
        if (TokenUtils.peek(parser).text.equals("(")) {
            try {
                StringParser.ParsedString rawStr = StringParser.parseRawStrings(
                        parser, parser.ctx, parser.tokens, parser.tokenIndex, 1);
                parser.tokenIndex = rawStr.next;
                attrValue = rawStr.buffers.getFirst();
            } catch (PerlCompilerException e) {
                if (e.getMessage() != null && e.getMessage().contains("Can't find string terminator")) {
                    String loc = parser.ctx.errorUtil.warningLocation(parser.tokenIndex);
                    throw new PerlCompilerException(
                            "Unterminated attribute parameter in attribute list" + loc + ".\n");
                }
                throw e;
            }
        }

        // Add attribute to field node as annotation
        fieldNode.setAnnotation("attr:" + attrName, attrValue);
    }
}
