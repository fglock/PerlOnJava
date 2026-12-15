package org.perlonjava.frontend.analysis;

import org.perlonjava.frontend.astnode.BinaryOperatorNode;
import org.perlonjava.frontend.astnode.BlockNode;
import org.perlonjava.frontend.astnode.FormatNode;
import org.perlonjava.frontend.astnode.For1Node;
import org.perlonjava.frontend.astnode.IdentifierNode;
import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.astnode.StringNode;
import org.perlonjava.frontend.astnode.SubroutineNode;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Finds scalar lexicals whose values cannot become references, strings, or tied values. */
public final class IntegerOnlyLexicalAnalysis {
    public static final String ANNOTATION = "integerOnlyLexical";

    private static final Set<String> INTEGER_OPERATORS = Set.of(
            "+", "-", "*", "&", "|", "^", "binary&", "binary|", "binary^", "<<", ">>");
    private static final Set<String> SAFE_READ_OPERATORS = Set.of(
            "+", "-", "*", "/", "%", "&", "|", "^", "binary&", "binary|",
            "binary^", "<<", ">>", "==", "!=", "<", ">", "<=", ">=", "<=>",
            "&&", "||", "!", "~", "abs", "int", "defined", "length", ".", "return");
    private static final Set<String> MUTATING_OPERATORS = Set.of(
            "local", "tie", "untie", "chop", "chomp", "read", "readline", "getc",
            "vec", "substr", "pos", "eval", "format");

    private static final ClassValue<Field[]> AST_FIELDS = new ClassValue<>() {
        @Override
        protected Field[] computeValue(Class<?> type) {
            return type.getFields();
        }
    };

    private IntegerOnlyLexicalAnalysis() {}

    /** Annotate qualifying declarations under one subroutine compilation unit. */
    public static Set<String> annotate(Node root) {
        if (root == null) return Set.of();
        List<Node> nodes = new ArrayList<>();
        Map<Node, Node> parents = new IdentityHashMap<>();
        if (!collect(root, nodes, parents)) return Set.of();
        // An AST root has no parent in this compilation unit, even if a node
        // reachable from it refers back to the root through metadata.
        parents.remove(root);

        Map<String, List<OperatorNode>> declarations = new LinkedHashMap<>();
        for (Node node : nodes) {
            if (node instanceof OperatorNode operator && "my".equals(operator.operator)) {
                for (OperatorNode target : scalarTargets(operator.operand)) {
                    String name = scalarName(target);
                    if (name != null) declarations.computeIfAbsent(name, ignored -> new ArrayList<>())
                            .add(target);
                }
            }
        }
        if (declarations.isEmpty() || containsDynamicNameAccess(nodes)) return Set.of();

        Set<String> invalid = new LinkedHashSet<>();
        Map<String, Set<String>> dependencies = new LinkedHashMap<>();
        Set<Node> declarationTargets = Collections.newSetFromMap(new IdentityHashMap<>());
        for (List<OperatorNode> targets : declarations.values()) declarationTargets.addAll(targets);

        for (Node node : nodes) {
            if (node instanceof BinaryOperatorNode binary && "=".equals(binary.operator)) {
                List<OperatorNode> targets = assignedScalarTargets(binary.left);
                if (!targets.isEmpty()) {
                    boolean simpleTarget = isSingleScalarTarget(binary.left);
                    boolean integerValue = simpleTarget && isIntegerExpression(binary.right);
                    for (OperatorNode target : targets) {
                        String name = scalarName(target);
                        if (!integerValue && name != null) invalid.add(name);
                        if (integerValue && name != null) {
                            dependencies.computeIfAbsent(name, ignored -> new LinkedHashSet<>())
                                    .addAll(expressionVariableNames(binary.right));
                        }
                    }
                }
            } else if (node instanceof OperatorNode operator
                    && ("++".equals(operator.operator) || "--".equals(operator.operator))) {
                // Increment and decrement preserve the integer-only value domain.
            } else if (node instanceof BinaryOperatorNode binary
                    && isAssignmentOperator(binary.operator)) {
                for (OperatorNode target : scalarTargets(binary.left)) {
                    String name = scalarName(target);
                    if (name != null) invalid.add(name);
                }
            }
        }

        Set<String> unique = new LinkedHashSet<>();
        for (Map.Entry<String, List<OperatorNode>> entry : declarations.entrySet()) {
            if (entry.getValue().size() == 1) unique.add(entry.getKey());
            else invalid.add(entry.getKey());
        }
        for (String name : unique) {
            List<OperatorNode> targets = declarations.get(name);
            for (OperatorNode target : targets) {
                Node declaration = parents.get(target);
                if (declaration instanceof ListNode list) {
                    Node owner = parents.get(list);
                    if (owner instanceof OperatorNode my && "my".equals(my.operator)) {
                        Node assignment = parents.get(my);
                        if (assignment instanceof BinaryOperatorNode binary
                                && "=".equals(binary.operator)) invalid.add(name);
                    }
                } else if (declaration instanceof OperatorNode my && "my".equals(my.operator)) {
                    Node assignment = parents.get(my);
                    if (assignment instanceof BinaryOperatorNode binary
                            && "=".equals(binary.operator)
                            && !isIntegerExpression(binary.right)) invalid.add(name);
                }
                if (Boolean.TRUE.equals(target.getAnnotation("isDeclaredReference"))
                        || hasAttributes(target, parents)
                        || hasUnsafeAncestor(target, parents, root)) invalid.add(name);
            }
        }

        for (Node node : nodes) {
            if (!(node instanceof OperatorNode variable) || scalarName(variable) == null) continue;
            String name = scalarName(variable);
            if (!unique.contains(name) || declarationTargets.contains(variable)) continue;
            Node parent = parents.get(variable);
            if (isDirectAssignmentTarget(variable, parent)) {
                if (!(parent instanceof BinaryOperatorNode binary
                        && "=".equals(binary.operator)
                        && isIntegerExpression(binary.right))) invalid.add(name);
                continue;
            }
            if (isIncrementTarget(variable, parent)) continue;
            if (hasUnsafeAncestor(variable, parents, root)) invalid.add(name);
        }
        for (Node node : nodes) {
            if (node instanceof For1Node loop) {
                for (OperatorNode target : scalarTargets(loop.variable)) {
                    String name = scalarName(target);
                    if (name != null) invalid.add(name);
                }
            }
        }

        Set<String> eligible = new LinkedHashSet<>(unique);
        eligible.removeAll(invalid);
        boolean changed;
        do {
            changed = false;
            for (String name : new ArrayList<>(eligible)) {
                for (String dependency : dependencies.getOrDefault(name, Set.of())) {
                    if (!eligible.contains(dependency)) {
                        eligible.remove(name);
                        changed = true;
                        break;
                    }
                }
            }
        } while (changed);

        for (String name : eligible) {
            for (OperatorNode declaration : declarations.get(name)) {
                declaration.setAnnotation(ANNOTATION, Boolean.TRUE);
            }
        }
        return Set.copyOf(eligible);
    }

    private static boolean containsDynamicNameAccess(List<Node> nodes) {
        for (Node node : nodes) {
            if (node instanceof FormatNode) return true;
            if (node instanceof OperatorNode operator
                    && ("eval".equals(operator.operator) || "format".equals(operator.operator))) return true;
        }
        return false;
    }

    private static boolean hasAttributes(Node target, Map<Node, Node> parents) {
        Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Node node = parents.get(target); node != null; node = parents.get(node)) {
            if (!seen.add(node)) return true;
            if (node instanceof OperatorNode operator && "my".equals(operator.operator)) {
                return operator.getAnnotation("attributes") != null;
            }
        }
        return false;
    }

    private static boolean hasUnsafeAncestor(Node variable, Map<Node, Node> parents, Node root) {
        Node child = variable;
        Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Node parent = parents.get(child); parent != null && child != root;
             child = parent, parent = parents.get(parent)) {
            if (!seen.add(parent)) return true;
            if (parent instanceof SubroutineNode) return true;
            if (parent instanceof BinaryOperatorNode binary) {
                if ("(".equals(binary.operator)) return true;
                if ("->".equals(binary.operator)) {
                    if (binary.right instanceof ListNode || binary.right instanceof StringNode) return true;
                    continue;
                }
                if (!"=".equals(binary.operator) && !SAFE_READ_OPERATORS.contains(binary.operator)) {
                    return true;
                }
            } else if (parent instanceof OperatorNode operator) {
                if (MUTATING_OPERATORS.contains(operator.operator)) return true;
                if (!"$".equals(operator.operator) && !"my".equals(operator.operator)
                        && !"++".equals(operator.operator) && !"--".equals(operator.operator)
                        && !SAFE_READ_OPERATORS.contains(operator.operator)) return true;
            }
        }
        return false;
    }

    private static boolean isDirectAssignmentTarget(OperatorNode variable, Node parent) {
        return parent instanceof BinaryOperatorNode binary && binary.left == variable;
    }

    private static boolean isIncrementTarget(OperatorNode variable, Node parent) {
        return parent instanceof OperatorNode operator
                && ("++".equals(operator.operator) || "--".equals(operator.operator))
                && operator.operand == variable;
    }

    private static boolean isAssignmentOperator(String operator) {
        return operator.endsWith("=") && !Set.of("=", "==", "!=", "<=", ">=", "=>").contains(operator);
    }

    private static boolean isIntegerExpression(Node node) {
        if (node == null) return false;
        while (node instanceof ListNode list && list.elements.size() == 1) node = list.elements.getFirst();
        if (node instanceof NumberNode number) return isIntegerLiteral(number.value);
        if (node instanceof OperatorNode variable) return scalarName(variable) != null;
        if (node instanceof OperatorNode unary && "~".equals(unary.operator)) {
            return isIntegerExpression(unary.operand);
        }
        if (node instanceof BinaryOperatorNode binary && INTEGER_OPERATORS.contains(binary.operator)) {
            return isIntegerExpression(binary.left) && isIntegerExpression(binary.right);
        }
        return false;
    }

    private static boolean isIntegerLiteral(String text) {
        String value = text.replace("_", "");
        if (value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character < '0' || character > '9') return false;
        }
        return true;
    }

    private static Set<String> expressionVariableNames(Node node) {
        Set<String> names = new LinkedHashSet<>();
        collectExpressionVariables(node, names);
        return names;
    }

    private static void collectExpressionVariables(Node node, Set<String> names) {
        if (node instanceof OperatorNode operator) {
            String name = scalarName(operator);
            if (name != null) names.add(name);
            else if (operator.operand != null) collectExpressionVariables(operator.operand, names);
        } else if (node instanceof BinaryOperatorNode binary) {
            collectExpressionVariables(binary.left, names);
            collectExpressionVariables(binary.right, names);
        } else if (node instanceof ListNode list) {
            for (Node element : list.elements) collectExpressionVariables(element, names);
        }
    }

    private static boolean isSingleScalarTarget(Node node) {
        if (node instanceof OperatorNode my && "my".equals(my.operator)) node = my.operand;
        return !scalarTargets(node).isEmpty() && scalarTargets(node).size() == 1
                && scalarTargets(node).getFirst() == node;
    }

    private static List<OperatorNode> assignedScalarTargets(Node node) {
        if (node instanceof OperatorNode my && "my".equals(my.operator)) return scalarTargets(my.operand);
        return scalarTargets(node);
    }

    private static List<OperatorNode> scalarTargets(Node node) {
        List<OperatorNode> targets = new ArrayList<>();
        if (node instanceof OperatorNode my && "my".equals(my.operator)) {
            targets.addAll(scalarTargets(my.operand));
        } else if (node instanceof ListNode list) {
            for (Node child : list.elements) targets.addAll(scalarTargets(child));
        } else if (node instanceof OperatorNode operator && "$".equals(operator.operator)
                && operator.operand instanceof IdentifierNode) {
            targets.add(operator);
        }
        return targets;
    }

    private static String scalarName(OperatorNode node) {
        if (node != null && "$".equals(node.operator) && node.operand instanceof IdentifierNode id) {
            return id.name;
        }
        return null;
    }

    private static boolean collect(Node root, List<Node> nodes, Map<Node, Node> parents) {
        Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Node> pending = new ArrayList<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            Node node = pending.removeLast();
            if (node == null || !seen.add(node)) continue;
            nodes.add(node);
            for (Field field : AST_FIELDS.get(node.getClass())) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                try {
                    Object value = field.get(node);
                    if (value instanceof Node child) {
                        parents.putIfAbsent(child, node);
                        pending.add(child);
                    } else if (value instanceof Iterable<?> children) {
                        for (Object item : children) if (item instanceof Node child) {
                            parents.putIfAbsent(child, node);
                            pending.add(child);
                        }
                    } else if (value != null && value.getClass().isArray()
                            && Node.class.isAssignableFrom(value.getClass().getComponentType())) {
                        for (int i = 0; i < Array.getLength(value); i++) {
                            Object item = Array.get(value, i);
                            if (item instanceof Node child) {
                                parents.putIfAbsent(child, node);
                                pending.add(child);
                            }
                        }
                    }
                } catch (IllegalAccessException | RuntimeException inaccessible) {
                    return false;
                }
            }
        }
        return true;
    }
}
