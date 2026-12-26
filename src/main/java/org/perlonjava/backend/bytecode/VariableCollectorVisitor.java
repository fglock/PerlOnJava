package org.perlonjava.backend.bytecode;

import org.perlonjava.frontend.analysis.Visitor;
import org.perlonjava.frontend.astnode.*;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * AST visitor that collects all variable references.
 * Used by BytecodeCompiler to detect closure variables.
 *
 * <p>This visitor traverses the entire AST and records every variable reference.
 * Variables are represented as OperatorNode with sigil operators ($, @, %, &)
 * wrapping an IdentifierNode.</p>
 *
 * <p>Example: $x is represented as OperatorNode("$", IdentifierNode("x"))</p>
 */
public class VariableCollectorVisitor implements Visitor {
    private final Set<String> variables;
    private final Set<String> declaredVariables;
    private final Map<String, String> declaredOurVariables;
    private boolean hasEvalString = false;
    private boolean hasStateVariableDeclarations = false;
    private boolean requiresAllRuntimeLexicals = false;
    private final Deque<Set<String>> localScopes = new ArrayDeque<>();
    private int subroutineDepth = 0;

    /**
     * Create a new VariableCollectorVisitor.
     *
     * @param variables Set to populate with variable names (will be modified)
     */
    public VariableCollectorVisitor(Set<String> variables) {
        this(variables, null);
    }

    public VariableCollectorVisitor(Set<String> variables, Set<String> declaredVariables) {
        this(variables, declaredVariables, null);
    }

    public VariableCollectorVisitor(Set<String> variables, Set<String> declaredVariables,
            Map<String, String> declaredOurVariables) {
        this.variables = variables;
        this.declaredVariables = declaredVariables;
        this.declaredOurVariables = declaredOurVariables;
        this.localScopes.push(new HashSet<>());
    }

    /**
     * Returns true if the traversed AST contains an eval STRING (not eval BLOCK).
     * When eval STRING is present, any variable could be referenced at runtime,
     * so closure variable filtering should be disabled.
     */
    public boolean hasEvalString() {
        return hasEvalString;
    }

    /** Returns whether the current subroutine body declares a state variable. */
    public boolean hasStateVariableDeclarations() {
        return hasStateVariableDeclarations;
    }

    /**
     * Returns true when runtime-generated source can reference any visible
     * lexical, rather than only the variable nodes present in the static AST.
     * This includes eval STRING and executable regex interpolation whose
     * string overload can produce callback source at match time.
     */
    public boolean requiresAllRuntimeLexicals() {
        return requiresAllRuntimeLexicals;
    }

    /**
     * Returns the {@code our} declarations made directly in a compilation unit
     * (file, require, or eval STRING body), mapping each sigiled name to its
     * declaring package. Declarations inside nested subroutines belong to those
     * subroutines and are excluded.
     */
    public static Map<String, String> declaredOurVariables(Node ast) {
        Map<String, String> declared = new LinkedHashMap<>();
        if (ast != null) {
            ast.accept(new VariableCollectorVisitor(new HashSet<>(), null, declared));
        }
        return declared;
    }

    private boolean isDeclarationOperator(String op) {
        return op.equals("my") || op.equals("state") || op.equals("our");
    }

    private boolean isVariableOperator(String op) {
        return op.equals("$") || op.equals("@") || op.equals("%") || op.equals("&");
    }

    private boolean hasDynamicRegexPattern(OperatorNode node) {
        if (!(node.operand instanceof ListNode operands)
                || operands.elements == null || operands.elements.isEmpty()) {
            return false;
        }
        return !(operands.elements.getFirst() instanceof StringNode);
    }

    private boolean isDeclaredLocal(String varName) {
        for (Set<String> scope : localScopes) {
            if (scope.contains(varName)) return true;
        }
        return false;
    }

    private void declare(String varName) {
        declare(varName, null);
    }

    private void declare(String varName, String declaration) {
        localScopes.peek().add(varName);
        if (declaredVariables != null && subroutineDepth == 0
                && ("my".equals(declaration) || "state".equals(declaration))) {
            declaredVariables.add(varName);
        }
    }

    private void declareFrom(Node node) {
        declareFrom(node, null);
    }

    private void declareFrom(Node node, String declaration) {
        if (node == null) return;
        if (node instanceof OperatorNode opNode) {
            if (isDeclarationOperator(opNode.operator)) {
                declareFrom(opNode.operand, opNode.operator);
            } else if (isVariableOperator(opNode.operator)
                    && opNode.operand instanceof IdentifierNode idNode) {
                declare(opNode.operator + idNode.name, declaration);
            } else {
                declareFrom(opNode.operand, declaration);
            }
        } else if (node instanceof ListNode listNode && listNode.elements != null) {
            for (Node element : listNode.elements) {
                declareFrom(element, declaration);
            }
        }
    }

    private void collectOurDeclaration(OperatorNode node) {
        Object annotatedPackage = node.getAnnotation("ourPackage");
        collectOurFrom(node.operand, annotatedPackage instanceof String value ? value : "main");
    }

    private void collectOurFrom(Node node, String packageName) {
        if (node == null || declaredOurVariables == null || subroutineDepth != 0) return;
        if (node instanceof OperatorNode opNode) {
            if (isVariableOperator(opNode.operator)
                    && opNode.operand instanceof IdentifierNode idNode) {
                declaredOurVariables.put(opNode.operator + idNode.name, packageName);
            } else {
                collectOurFrom(opNode.operand, packageName);
            }
        } else if (node instanceof ListNode listNode && listNode.elements != null) {
            for (Node element : listNode.elements) collectOurFrom(element, packageName);
        }
    }

    private boolean containsDeclaration(Node node) {
        if (node == null) return false;
        if (node instanceof OperatorNode opNode) {
            return isDeclarationOperator(opNode.operator) || containsDeclaration(opNode.operand);
        }
        if (node instanceof ListNode listNode && listNode.elements != null) {
            for (Node element : listNode.elements) {
                if (containsDeclaration(element)) return true;
            }
        }
        return false;
    }

    private void visitAssignmentTarget(Node node) {
        if (node == null) return;
        if (node instanceof OperatorNode opNode && isDeclarationOperator(opNode.operator)) {
            if (opNode.operator.equals("state") && subroutineDepth == 0) {
                hasStateVariableDeclarations = true;
            }
            if (opNode.operator.equals("our")) {
                collectOurDeclaration(opNode);
            }
            declareFrom(opNode.operand, opNode.operator);
            return;
        }
        if (node instanceof ListNode listNode && listNode.elements != null) {
            for (Node element : listNode.elements) {
                visitAssignmentTarget(element);
            }
            return;
        }
        node.accept(this);
    }

    @Override
    public void visit(IdentifierNode node) {
        // Leaf node - nothing to traverse
    }

    @Override
    public void visit(OperatorNode node) {
        String op = node.operator;

        // Detect eval STRING (eval BLOCK is represented as a SubroutineNode, not here).
        // Runtime-generated source normally requires all visible variables. A
        // constant source string with no sigils and no nested eval cannot name a
        // Perl variable, so it does not need to pin an unrelated lexical pad.
        if (op.equals("eval") || op.equals("evalbytes")) {
            hasEvalString = true;
            if (evalMayReadRuntimeLexicals(node)) {
                requiresAllRuntimeLexicals = true;
            }
        } else if (op.equals("regexTemplate")) {
            requiresAllRuntimeLexicals = true;
        } else if ((op.equals("quoteRegex") || op.equals("matchRegex"))
                && hasDynamicRegexPattern(node)) {
            // A blessed interpolation can turn an otherwise ordinary dynamic
            // pattern into executable callback source through dot overload.
            requiresAllRuntimeLexicals = true;
        }

        // Check if this is a variable reference (sigil + identifier)
        if (isDeclarationOperator(op)) {
            if (op.equals("state") && subroutineDepth == 0) {
                hasStateVariableDeclarations = true;
            }
            if (op.equals("our")) {
                collectOurDeclaration(node);
            }
            declareFrom(node.operand, op);
            return;
        }

        if (isVariableOperator(op) && node.operand instanceof IdentifierNode idNode) {
            // This is a variable reference
            String hiddenVarName = node.getAnnotation("hiddenVarName") instanceof String hidden
                    ? hidden : null;
            String varName = hiddenVarName != null && op.equals("$")
                    && hiddenVarName.contains("__lexmethod_")
                    ? "$" + hiddenVarName
                    : op + idNode.name;
            if (!isDeclaredLocal(varName)) {
                variables.add(varName);
            }
        }

        // $#arr references @arr (array last index)
        if (op.equals("$#") && node.operand instanceof IdentifierNode idNode) {
            String varName = "@" + idNode.name;
            if (!isDeclaredLocal(varName)) {
                variables.add(varName);
            }
        }

        // Visit operand if it exists
        if (node.operand != null) {
            node.operand.accept(this);
        }

        // A matched when clause stores its implicit result on the synthetic
        // `last` node rather than leaving the result in the block's children.
        // The result is still executable code and can contain lexical reads
        // that an enclosing closure must capture.
        Object implicitGivenResult = node.getAnnotation("implicitGivenResult");
        if (implicitGivenResult instanceof Node result) {
            result.accept(this);
        }
    }

    private boolean evalMayReadRuntimeLexicals(OperatorNode node) {
        Node operand = node.operand;
        if (operand instanceof ListNode list
                && list.elements != null
                && list.elements.size() == 1) {
            operand = list.elements.getFirst();
        }
        if (!(operand instanceof StringNode literal)) {
            return true;
        }

        String source = literal.value;
        // Any sigil may name a lexical, including in code that is itself
        // generated by the eval. A nested eval can then refer to variables not
        // present in this constant source, so retain the broad capture set.
        if (source.indexOf('$') >= 0 || source.indexOf('@') >= 0
                || source.indexOf('%') >= 0 || source.indexOf('&') >= 0) {
            return true;
        }
        // Even without a literal sigil, nested runtime compilation can build a
        // variable name dynamically (for example with chr(36)).
        return source.matches("(?s).*\\beval(?:bytes)?\\b.*");
    }

    @Override
    public void visit(BinaryOperatorNode node) {
        if ("=".equals(node.operator) && containsDeclaration(node.left)) {
            if (node.right != null) {
                node.right.accept(this);
            }
            visitAssignmentTarget(node.left);
            return;
        }

        // $a{key}, @a{keys}, %a{keys} all access hash %a
        if ("{".equals(node.operator) && node.left instanceof OperatorNode leftOp
                && ("$".equals(leftOp.operator) || "@".equals(leftOp.operator) || "%".equals(leftOp.operator))
                && leftOp.operand instanceof IdentifierNode idNode) {
            String varName = "%" + idNode.name;
            if (!isDeclaredLocal(varName)) {
                variables.add(varName);
            }
        }
        // $a[idx], @a[indices], %a[indices] all access array @a
        if ("[".equals(node.operator) && node.left instanceof OperatorNode leftOp
                && ("$".equals(leftOp.operator) || "@".equals(leftOp.operator) || "%".equals(leftOp.operator))
                && leftOp.operand instanceof IdentifierNode idNode) {
            String varName = "@" + idNode.name;
            if (!isDeclaredLocal(varName)) {
                variables.add(varName);
            }
        }
        if (node.left != null) {
            node.left.accept(this);
        }
        if (node.right != null) {
            node.right.accept(this);
        }
    }

    @Override
    public void visit(BlockNode node) {
        localScopes.push(new HashSet<>());
        if (node.elements != null) {
            for (Node element : node.elements) {
                if (element != null) {
                    element.accept(this);
                }
            }
        }
        localScopes.pop();
    }

    @Override
    public void visit(ListNode node) {
        if (node.handle != null) {
            node.handle.accept(this);
        }
        if (node.elements != null) {
            for (Node element : node.elements) {
                if (element != null) {
                    element.accept(this);
                }
            }
        }
    }

    @Override
    public void visit(HashLiteralNode node) {
        if (node.elements != null) {
            for (Node element : node.elements) {
                if (element != null) {
                    element.accept(this);
                }
            }
        }
    }

    @Override
    public void visit(ArrayLiteralNode node) {
        if (node.elements != null) {
            for (Node element : node.elements) {
                if (element != null) {
                    element.accept(this);
                }
            }
        }
    }

    @Override
    public void visit(NumberNode node) {
        // Leaf node - nothing to traverse
    }

    @Override
    public void visit(StringNode node) {
        // Leaf node - nothing to traverse
    }

    @Override
    public void visit(For1Node node) {
        localScopes.push(new HashSet<>());
        if (node.list != null) {
            node.list.accept(this);
        }
        if (node.variable != null) {
            visitAssignmentTarget(node.variable);
        }
        if (node.body != null) {
            node.body.accept(this);
        }
        if (node.continueBlock != null) {
            node.continueBlock.accept(this);
        }
        localScopes.pop();
    }

    @Override
    public void visit(For3Node node) {
        localScopes.push(new HashSet<>());
        if (node.initialization != null) {
            node.initialization.accept(this);
        }
        if (node.condition != null) {
            node.condition.accept(this);
        }
        if (node.increment != null) {
            node.increment.accept(this);
        }
        if (node.body != null) {
            node.body.accept(this);
        }
        // continueBlock holds variables referenced by `while {} continue { ... }`.
        // Forgetting this caused the selective-capture optimisation in
        // SubroutineParser to drop those lexicals from the closure, which
        // tripped HTML/Element.pm's look_down at runtime with a
        // "Global symbol $nillio requires explicit package name" error.
        if (node.continueBlock != null) {
            node.continueBlock.accept(this);
        }
        localScopes.pop();
    }

    @Override
    public void visit(IfNode node) {
        if (node.condition != null) {
            node.condition.accept(this);
        }
        if (node.thenBranch != null) {
            node.thenBranch.accept(this);
        }
        if (node.elseBranch != null) {
            node.elseBranch.accept(this);
        }
    }

    @Override
    public void visit(TernaryOperatorNode node) {
        if (node.condition != null) {
            node.condition.accept(this);
        }
        if (node.trueExpr != null) {
            node.trueExpr.accept(this);
        }
        if (node.falseExpr != null) {
            node.falseExpr.accept(this);
        }
    }

    @Override
    public void visit(SubroutineNode node) {
        subroutineDepth++;
        try {
            if (node.block != null) {
                node.block.accept(this);
            }
        } finally {
            subroutineDepth--;
        }
    }

    @Override
    public void visit(TryNode node) {
        if (node.tryBlock != null) {
            node.tryBlock.accept(this);
        }
        for (var clause : node.catchClauses) {
            if (clause.filterExpression != null) clause.filterExpression.accept(this);
            if (clause.catchBlock != null) clause.catchBlock.accept(this);
        }
        if (node.finallyBlock != null) {
            node.finallyBlock.accept(this);
        }
    }

    @Override
    public void visit(DeferNode node) {
        if (node.block != null) {
            node.block.accept(this);
        }
    }

    @Override
    public void visit(LabelNode node) {
        // LabelNode is just a label marker with no children
    }

    @Override
    public void visit(CompilerFlagNode node) {
        // Leaf node - nothing to traverse
    }

    @Override
    public void visit(FormatNode node) {
        // Don't traverse format contents
    }

    @Override
    public void visit(FormatLine node) {
        // Don't traverse format line contents
    }
}
