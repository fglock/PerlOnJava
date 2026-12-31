package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.astnode.IdentifierNode;
import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;

/**
 * Handles the bytecode emission for Perl operator nodes during compilation.
 * This class contains methods to process different types of Perl operators and
 * generate appropriate JVM bytecode.
 */
public class EmitOperatorNode {
    private static String posAggregateOperand(Node operand) {
        if (operand instanceof ListNode list && list.elements.size() == 1) {
            operand = list.elements.getFirst();
        }
        if (operand instanceof OperatorNode operator
                && (operator.operator.equals("@") || operator.operator.equals("%"))) {
            return operator.operator.equals("@") ? "array" : "hash";
        }
        return null;
    }


    /**
     * Main entry point for emitting operator node bytecode.
     * Processes various Perl operators and delegates to specific handler methods.
     *
     * @param emitterVisitor The visitor that walks the AST
     * @param node           The operator node to process
     */
    public static void emitOperatorNode(EmitterVisitor emitterVisitor, OperatorNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(OperatorNode) " + node.operator + " in context " + emitterVisitor.ctx.contextType);

        switch (node.operator) {
            case "await" -> {
                node.operand.accept(emitterVisitor.with(
                        org.perlonjava.runtime.runtimetypes.RuntimeContextType.SCALAR));
                emitterVisitor.pushCallContext();
                emitterVisitor.ctx.mv.visitMethodInsn(
                        org.objectweb.asm.Opcodes.INVOKESTATIC,
                        "org/perlonjava/backend/bytecode/FutureAsyncAwaitRuntime",
                        "wait",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)"
                                + "Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                        false);
            }
            // Subroutine related
            case "__SUB__" -> EmitSubroutine.handleSelfCallOperator(emitterVisitor, node);
            case "__CLASS__" -> emitterVisitor.ctx.mv.visitMethodInsn(
                    org.objectweb.asm.Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "currentClassName",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            case "package", "class" -> EmitOperator.handlePackageOperator(emitterVisitor, node);

            // Variable access operators
            case "$", "@", "%", "*", "&" -> EmitVariable.handleVariableOperator(emitterVisitor, node);

            // Operations that take a list of operands
            case "keys", "values", "pack", "mkdir", "opendir", "seekdir", "crypt", "vec", "read", "chmod" ->
                    EmitOperator.handleOpWithList(emitterVisitor, node);

            case "each" -> EmitOperator.handleEach(emitterVisitor, node);

            case "lock" -> {
                if (node.operand == null
                        || (node.operand instanceof ListNode arguments
                        && arguments.elements.isEmpty())) {
                    throw new PerlCompilerException(node.tokenIndex,
                            "Not enough arguments for lock", emitterVisitor.ctx.errorUtil);
                }
                // lock is parsed through its prototype and its runtime handler
                // receives the call context followed by a RuntimeBase array.
                // handleOpWithList produces a RuntimeList and omits the context,
                // leaving an invalid JVM operand stack.
                EmitOperator.handleOperator(emitterVisitor, node);
            }

            // Variable declarations
            case "our", "state", "my" -> EmitVariable.handleMyOperator(emitterVisitor, node);

            // Control flow
            case "next", "redo", "last" -> EmitControlFlow.handleNextOperator(emitterVisitor, node);
            case "return" -> EmitControlFlow.handleReturnOperator(emitterVisitor, node);
            case "goto" -> EmitControlFlow.handleGotoLabel(emitterVisitor, node);

            // Eval operations
            case "eval", "evalbytes" -> EmitEval.handleEvalOperator(emitterVisitor, node);

            // Unary operators
            case "unaryMinus" -> {
                // A raw NumberNode has not been rewritten by overload::constant.
                // Emit a negative integer as its cached immutable literal instead
                // of dispatching through the general unary-overload path.
                // Non-integer and out-of-range literals retain the generic path.
                if (node.operand instanceof NumberNode numberNode) {
                    try {
                        int value = Integer.parseInt(numberNode.value.replace("_", ""));
                        if (value > 0) {
                            EmitLiteral.emitNumber(emitterVisitor.ctx,
                                    new NumberNode(Integer.toString(-value), numberNode.tokenIndex));
                            break;
                        }
                    } catch (NumberFormatException ignored) {
                        // Retain the generic path for non-integer and large literals.
                    }
                }
                Object integerAnnotation = node.getAnnotation("useInteger");
                boolean useInteger = integerAnnotation instanceof Boolean value
                        ? value
                        : emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER);
                EmitOperator.handleUnaryDefaultCase(node,
                        useInteger ? "integerUnaryMinus" : "unaryMinus", emitterVisitor);
            }
            case "~" -> {
                // Use integer bitwise NOT when "use integer" is in effect
                Object integerAnnotation = node.getAnnotation("useInteger");
                boolean useInteger = integerAnnotation instanceof Boolean value
                        ? value
                        : emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER);
                if (useInteger) {
                    EmitOperator.handleUnaryDefaultCase(node, "integerBitwiseNot", emitterVisitor);
                } else {
                    // Use the operator key "~" for OperatorHandler lookup
                    EmitOperator.handleUnaryDefaultCase(node, "~", emitterVisitor);
                }
            }
            case "binary~" -> {
                Object integerAnnotation = node.getAnnotation("useInteger");
                boolean useInteger = integerAnnotation instanceof Boolean value
                        ? value
                        : emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER);
                EmitOperator.handleUnaryDefaultCase(node,
                        useInteger ? "integerBitwiseNot" : "binary~", emitterVisitor);
            }
            case "~." -> EmitOperator.handleUnaryDefaultCase(node, "~.", emitterVisitor);
            case "!", "not" -> EmitOperator.handleLogicalNot(node, emitterVisitor);
            case "int" -> EmitOperator.handleUnaryDefaultCase(node, "int", emitterVisitor);

            // Auto-increment/decrement operators
            case "++" -> EmitOperator.handleUnaryDefaultCase(node, "preAutoIncrement", emitterVisitor);
            case "--" -> EmitOperator.handleUnaryDefaultCase(node, "preAutoDecrement", emitterVisitor);
            case "++postfix" -> {
                boolean discardedLexicalIncrement = false;
                if (emitterVisitor.ctx.contextType
                        == org.perlonjava.runtime.runtimetypes.RuntimeContextType.VOID
                        && node.operand instanceof OperatorNode operand
                        && "$".equals(operand.operator)
                        && operand.operand instanceof IdentifierNode identifier) {
                    var entry = emitterVisitor.ctx.symbolTable
                            .getSymbolEntry("$" + identifier.name);
                    discardedLexicalIncrement = entry != null && "my".equals(entry.decl());
                }
                // Perl's peephole optimizer turns a postfix increment whose
                // value is discarded into preinc; doing the same avoids
                // copying the old value only to drop it.
                boolean voidContext = emitterVisitor.ctx.contextType
                        == org.perlonjava.runtime.runtimetypes.RuntimeContextType.VOID;
                EmitOperator.handleUnaryDefaultCase(
                        node,
                        discardedLexicalIncrement ? "postAutoIncrementVoid"
                                : voidContext ? "preAutoIncrement" : "postAutoIncrement",
                        emitterVisitor);
            }
            case "--postfix" -> EmitOperator.handleUnaryDefaultCase(node,
                    emitterVisitor.ctx.contextType
                            == org.perlonjava.runtime.runtimetypes.RuntimeContextType.VOID
                            ? "preAutoDecrement" : "postAutoDecrement",
                    emitterVisitor);

            // Special case for length under "use bytes"
            case "length" -> EmitOperator.handleLengthOperator(node, emitterVisitor);

            // Special case for chr under "use bytes"
            case "chr" -> EmitOperator.handleChrOperator(node, emitterVisitor);

            // Special case for ord under "use bytes"
            case "ord" -> EmitOperator.handleOrdOperator(node, emitterVisitor);

            // Standard unary functions
            case "fc" -> EmitOperator.handleFcOperator(node, emitterVisitor);
            case "lc" -> EmitOperator.handleLcOperator(node, emitterVisitor);
            case "uc" -> EmitOperator.handleUcOperator(node, emitterVisitor);
            case "lcfirst" -> EmitOperator.handleLcfirstOperator(node, emitterVisitor);
            case "ucfirst" -> EmitOperator.handleUcfirstOperator(node, emitterVisitor);
            case "abs", "chdir", "closedir", "cos", "exit", "exp",
                 "hex", "log",
                 "oct", "rand", "ref",
                 "rewinddir", "rmdir", "sin", "sleep", "sqrt",
                 "srand", "study", "telldir" ->
                    EmitOperator.handleUnaryDefaultCase(node, node.operator, emitterVisitor);

            case "quotemeta" -> {
                if (emitterVisitor.ctx.symbolTable.isFeatureCategoryEnabled("unicode_strings")) {
                    node.operand.accept(emitterVisitor.with(
                            org.perlonjava.runtime.runtimetypes.RuntimeContextType.SCALAR));
                    emitterVisitor.ctx.mv.visitMethodInsn(
                            org.objectweb.asm.Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/operators/StringOperators",
                            "quotemetaUnicode",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                    if (emitterVisitor.ctx.contextType
                            == org.perlonjava.runtime.runtimetypes.RuntimeContextType.VOID) {
                        EmitOperator.handleVoidContext(emitterVisitor);
                    } else if (emitterVisitor.ctx.contextType
                            == org.perlonjava.runtime.runtimetypes.RuntimeContextType.SCALAR) {
                        EmitOperator.handleScalarContext(emitterVisitor, node);
                    }
                } else {
                    EmitOperator.handleUnaryDefaultCase(node, node.operator, emitterVisitor);
                }
            }

            case "pos" -> {
                String aggregate = posAggregateOperand(node.operand);
                if (aggregate != null) {
                    throw new PerlCompilerException(node.tokenIndex,
                            "Can't modify " + aggregate + " dereference in match position",
                            emitterVisitor.ctx.errorUtil);
                }
                EmitOperator.handleUnaryDefaultCase(node,
                        emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)
                                ? "posBytes" : "pos",
                        emitterVisitor);
            }

            // Miscellaneous operators
            case "time", "wait" -> EmitOperator.handleTimeOperator(emitterVisitor, node);
            case "wantarray" -> EmitOperator.handleWantArrayOperator(emitterVisitor, node);
            case "getppid" -> EmitOperator.handleGetppidOperator(emitterVisitor, node);
            case "undef" -> EmitOperator.handleUndefOperator(emitterVisitor, node);
            case "gmtime", "localtime", "reset", "select", "times" ->
                    EmitOperator.handleTimeRelatedOperator(emitterVisitor, node);
            case "caller" -> EmitOperator.handleCallerOperator(emitterVisitor, node);
            case "prototype" -> EmitOperator.handlePrototypeOperator(emitterVisitor, node);
            case "require" -> EmitOperator.handleRequireOperator(emitterVisitor, node);
            case "doFile" -> EmitOperator.handleDoFileOperator(emitterVisitor, node);
            case "stat", "lstat" -> EmitOperator.handleStatOperator(emitterVisitor, node, node.operator);
            case "+" -> EmitOperator.handleUnaryPlusOperator(emitterVisitor, node);
            case "<>" -> EmitOperator.handleDiamondBuiltin(emitterVisitor, node);
            case "chop", "chomp" -> EmitOperator.handleChompBuiltin(emitterVisitor, node);
            case "readdir" -> EmitOperator.handleReaddirOperator(emitterVisitor, node);
            case "glob" -> EmitOperator.handleGlobBuiltin(emitterVisitor, node);
            case "rindex", "index" -> EmitOperator.handleIndexBuiltin(emitterVisitor, node);
            case "substr" -> EmitOperator.handleSubstrOperator(emitterVisitor, node);
            case "atan2" -> EmitOperator.handleAtan2(emitterVisitor, node);
            case "scalar" -> EmitOperator.handleScalar(emitterVisitor, node);
            case "delete", "exists" -> EmitOperatorDeleteExists.handleDeleteExists(emitterVisitor, node);
            case "delete_local" -> EmitOperatorDeleteExists.handleDeleteExists(emitterVisitor, node);
            case "defined" -> EmitOperatorDeleteExists.handleDefined(node, node.operator, emitterVisitor);
            case "local" -> {
                EmitOperatorLocal.handleLocal(emitterVisitor, node);
            }
            case "\\" -> EmitOperator.handleCreateReference(emitterVisitor, node);
            case "$#" -> EmitOperator.handleArrayUnaryBuiltin(emitterVisitor,
                    new OperatorNode("$#", new OperatorNode("@", node.operand, node.tokenIndex), node.tokenIndex),
                    "indexLastElem");
            case "system", "exec" -> EmitOperator.handleSystemBuiltin(emitterVisitor, node);

            // Error handling
            case "die", "warn" -> EmitOperator.handleDieBuiltin(emitterVisitor, node);

            // Array operations
            case "splice" -> EmitOperator.handleSpliceBuiltin(emitterVisitor, node);
            case "pop", "shift" -> EmitOperator.handleArrayUnaryBuiltin(emitterVisitor, node, node.operator);

            // Regular expression operations
            case "matchRegex" -> EmitRegex.handleMatchRegex(emitterVisitor, node);
            case "quoteRegex" -> EmitRegex.handleQuoteRegex(emitterVisitor, node);
            case "regexCallback" -> EmitRegex.handleRegexCallback(emitterVisitor, node);
            case "regexTemplate" -> EmitRegex.handleRegexTemplate(emitterVisitor, node);
            case "replaceRegex" -> EmitRegex.handleReplaceRegex(emitterVisitor, node);
            case "tr", "y" -> EmitRegex.handleTransliterate(emitterVisitor, node);
            case "qx" -> EmitRegex.handleSystemCommand(emitterVisitor, node);

            // File test operators
            case "-r", "-w", "-x", "-o",
                 "-R", "-W", "-X", "-O",
                 "-e", "-z", "-s",
                 "-f", "-d", "-l", "-p", "-S", "-b", "-c", "-t",
                 "-u", "-g", "-k",
                 "-T", "-B",
                 "-M", "-A", "-C" -> EmitOperatorFileTest.handleFileTestBuiltin(emitterVisitor, node);

            case "HEREDOC" -> handleMissingHeredoc(node);

            default -> EmitOperator.handleOperator(emitterVisitor, node);
        }
    }

    private static void handleMissingHeredoc(OperatorNode node) {
        throw new PerlCompilerException("HEREDOC marker " + node.getAnnotation("identifier") + " not found");
    }
}
