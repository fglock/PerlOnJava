package org.perlonjava.frontend.analysis;

import org.perlonjava.frontend.astnode.BinaryOperatorNode;
import org.perlonjava.frontend.astnode.BlockNode;
import org.perlonjava.frontend.astnode.IdentifierNode;
import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.astnode.SubroutineNode;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Marks scalar {@code my} declarations whose declaring statement is executed
 * before every read of the variable in the same compilation unit.
 * <p>
 * A lexical name is visible only after its declaration, inside the enclosing
 * block. When the declaration is a whole statement of that block, structured
 * control flow can reach a later read only by executing the statement, which
 * installs a live writable cell in the variable's slot. Only {@code goto}
 * can enter the block past the declaration, so a unit containing any
 * {@code goto} is left unmarked. Nested subroutines are separate units and
 * are not examined here.
 * <p>
 * The annotation value is the unit root, so a read compiled into a different
 * unit (a named sub or closure that captures the variable) never relies on it.
 */
public final class LexicalDeclarationDominanceAnalysis {
    public static final String ANNOTATION = "lexicalDeclarationDominatesReads";

    private static final ClassValue<Field[]> AST_FIELDS = new ClassValue<>() {
        @Override
        protected Field[] computeValue(Class<?> type) {
            return type.getFields();
        }
    };

    private LexicalDeclarationDominanceAnalysis() {}

    /**
     * Annotate qualifying declarations below {@code root}.
     *
     * @param root      the compilation unit body
     * @param excluded  a statement whose declarations must keep the general
     *                  read path (the read-only argument unpack), or null
     */
    public static void annotate(Node root, Node excluded) {
        if (root == null) return;
        List<BlockNode> blocks = new ArrayList<>();
        if (!collectBlocks(root, blocks)) return;
        for (BlockNode block : blocks) {
            for (Node statement : block.elements) {
                if (statement == null || statement == excluded) continue;
                OperatorNode declaration = statementDeclaration(statement);
                if (declaration == null) continue;
                markScalarTargets(declaration, root);
            }
        }
    }

    /** Collect blocks of this unit; fail when the unit contains a goto. */
    private static boolean collectBlocks(Node root, List<BlockNode> blocks) {
        Deque<Node> pending = new ArrayDeque<>();
        Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.push(root);
        while (!pending.isEmpty()) {
            Node node = pending.pop();
            if (node == null || !seen.add(node)) continue;
            if (node instanceof SubroutineNode && node != root) continue;
            if (node instanceof OperatorNode operator && "goto".equals(operator.operator)) {
                return false;
            }
            if (node instanceof BlockNode block) blocks.add(block);
            if (!pushChildren(node, pending)) return false;
        }
        return true;
    }

    private static OperatorNode statementDeclaration(Node statement) {
        if (statement instanceof OperatorNode operator && "my".equals(operator.operator)) {
            return operator;
        }
        if (statement instanceof BinaryOperatorNode assignment
                && "=".equals(assignment.operator)
                && assignment.left instanceof OperatorNode operator
                && "my".equals(operator.operator)) {
            return operator;
        }
        return null;
    }

    private static void markScalarTargets(OperatorNode declaration, Node root) {
        if (Boolean.TRUE.equals(declaration.getAnnotation("isDeclaredReference"))) return;
        Node operand = declaration.operand;
        if (operand instanceof ListNode list) {
            for (Node element : list.elements) {
                if (!isPlainScalarTarget(element)) {
                    // Declared references and nested forms keep the general path.
                    if (!isPlainAggregateTarget(element)) return;
                }
            }
            for (Node element : list.elements) {
                if (isPlainScalarTarget(element)) element.setAnnotation(ANNOTATION, root);
            }
        } else if (isPlainScalarTarget(operand)) {
            operand.setAnnotation(ANNOTATION, root);
        }
    }

    private static boolean isPlainScalarTarget(Node node) {
        return node instanceof OperatorNode scalar
                && "$".equals(scalar.operator)
                && scalar.operand instanceof IdentifierNode;
    }

    private static boolean isPlainAggregateTarget(Node node) {
        return node instanceof OperatorNode aggregate
                && ("@".equals(aggregate.operator) || "%".equals(aggregate.operator))
                && aggregate.operand instanceof IdentifierNode;
    }

    private static boolean pushChildren(Node node, Deque<Node> pending) {
        for (Field field : AST_FIELDS.get(node.getClass())) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            try {
                Object value = field.get(node);
                if (value instanceof Node child) {
                    pending.push(child);
                } else if (value instanceof List<?> children) {
                    for (int i = children.size() - 1; i >= 0; i--) {
                        Object child = children.get(i);
                        if (child instanceof Node childNode) pending.push(childNode);
                    }
                } else if (value instanceof Iterable<?> children) {
                    for (Object child : children) {
                        if (child instanceof Node childNode) pending.push(childNode);
                    }
                } else if (value instanceof Map<?, ?> children) {
                    for (Map.Entry<?, ?> entry : children.entrySet()) {
                        if (entry.getValue() instanceof Node childNode) pending.push(childNode);
                        if (entry.getKey() instanceof Node childNode) pending.push(childNode);
                    }
                } else if (value != null && value.getClass().isArray()
                        && Node.class.isAssignableFrom(value.getClass().getComponentType())) {
                    for (int i = Array.getLength(value) - 1; i >= 0; i--) {
                        Object child = Array.get(value, i);
                        if (child instanceof Node childNode) pending.push(childNode);
                    }
                }
            } catch (IllegalAccessException | RuntimeException inaccessible) {
                return false;
            }
        }
        return true;
    }
}
