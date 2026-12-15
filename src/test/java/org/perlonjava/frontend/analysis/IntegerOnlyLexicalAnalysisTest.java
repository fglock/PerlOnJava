package org.perlonjava.frontend.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.perlonjava.PerlRuntimeTestBase;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.backend.jvm.JavaClassInfo;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.parser.Parser;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class IntegerOnlyLexicalAnalysisTest extends PerlRuntimeTestBase {
    @Test
    void recognizesIntegerAssignmentsAndIncrement() throws Exception {
        BlockAnalysis analyzed = analyze("my $count; $count = 1 + 2; ++$count; $count;");

        assertEquals(Set.of("count"), analyzed.names());
        assertTrue(analyzed.hasAnnotation("count"));
        assertTrue(analyzed.declarations().stream().allMatch(declaration ->
                Boolean.TRUE.equals(declaration.getAnnotation(IntegerOnlyLexicalAnalysis.ANNOTATION))));
    }

    @Test
    void repeatedAnalysisDoesNotFollowItsRootAnnotationAsAnAstChild() throws Exception {
        BlockAnalysis analyzed = analyze("my $count = 1; ++$count; $count;");

        assertEquals(Set.of("count"), IntegerOnlyLexicalAnalysis.annotate(analyzed.root()));
    }

    @Test
    void marksOnlyStraightLineUsesWithKnownPlainValues() throws Exception {
        BlockAnalysis straightLine = analyze(""
                + "my $seed = 1; my $word; $word = $seed & 3; $word ^ $seed | 1;");

        assertTrue(hasUseAnnotation(straightLine.root(), "seed",
                IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_SIGNED_USE));
        assertTrue(hasUseAnnotation(straightLine.root(), "word",
                IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_WORD_USE));

        BlockAnalysis conditional = analyze(""
                + "my $seed = 1; if ($condition) { $seed = 2; } $seed & 3 | 1;");
        assertFalse(hasUseAnnotation(conditional.root(), "seed",
                IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_WORD_USE));

        BlockAnalysis overflow = analyze(""
                + "my $value = 9223372036854775807; ++$value; $value & 3;");
        assertFalse(hasUseAnnotation(overflow.root(), "value",
                IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_WORD_USE));
    }

    @Test
    void rejectsArgumentsReferencesCompoundWritesAndLoopVariables() throws Exception {
        BlockAnalysis analyzed = analyze(""
                + "my $argument = 1; mutate($argument); "
                + "my $alias = 2; my $ref = \\$alias; "
                + "my $compound = 3; $compound += 1; "
                + "for my $loop_item (1..3) { $loop_item = 2; }");

        assertTrue(analyzed.names().isEmpty());
        assertFalse(analyzed.hasAnnotation("argument"));
        assertFalse(analyzed.hasAnnotation("alias"));
        assertFalse(analyzed.hasAnnotation("compound"));

        assertTrue(analyze("mutate(my $argument);").names().isEmpty());
        assertTrue(analyze("tie my $tied, 'TestTie';").names().isEmpty());
    }

    @Test
    void rejectsListAssignmentAndUnitsWithDynamicNameAccess() throws Exception {
        BlockAnalysis list = analyze("my ($left, $right) = (1, 2); $left;");
        assertTrue(list.names().isEmpty());

        BlockAnalysis eval = analyze("my $count = 1; my $code = 'return $count'; eval $code; $count;");
        assertTrue(eval.names().isEmpty());

        BlockAnalysis format = analyze("my $count = 1; format OUT =\n$count\n.\n$count;");
        assertTrue(format.names().isEmpty());
    }

    private static BlockAnalysis analyze(String source) throws Exception {
        CompilerOptions options = new CompilerOptions();
        options.fileName = "integer_only_lexical_analysis.t";
        options.code = source;
        EmitterContext context = new EmitterContext(new JavaClassInfo(),
                new ScopedSymbolTable(), null, null, RuntimeContextType.VOID, true,
                new ErrorMessageUtil(options.fileName, List.of()), options, new RuntimeArray());
        Node root = new Parser(context, new Lexer(source).tokenize()).parse();
        Set<String> names = IntegerOnlyLexicalAnalysis.annotate(root);
        List<OperatorNode> declarations = new ArrayList<>();
        collectDeclarations(root, Collections.newSetFromMap(new IdentityHashMap<>()), declarations);
        return new BlockAnalysis(names, declarations, root);
    }

    private static void collectDeclarations(Node node, Set<Node> seen,
                                           List<OperatorNode> found) throws IllegalAccessException {
        if (node == null || !seen.add(node)) return;
        if (node instanceof OperatorNode operator && "my".equals(operator.operator)) {
            collectScalarTargets(operator.operand, found);
        }
        for (Field field : node.getClass().getFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            Object value = field.get(node);
            if (value instanceof Node child) collectDeclarations(child, seen, found);
            else if (value instanceof Iterable<?> children) {
                for (Object child : children) if (child instanceof Node childNode) {
                    collectDeclarations(childNode, seen, found);
                }
            }
        }
    }

    private static boolean hasUseAnnotation(Node node, String name, String annotation)
            throws IllegalAccessException {
        return hasUseAnnotation(node, name, annotation,
                Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static boolean hasUseAnnotation(Node node, String name, String annotation,
                                            Set<Node> seen) throws IllegalAccessException {
        if (node == null || !seen.add(node)) return false;
        if (node instanceof OperatorNode variable && "$".equals(variable.operator)
                && variable.operand instanceof org.perlonjava.frontend.astnode.IdentifierNode id
                && name.equals(id.name) && Boolean.TRUE.equals(variable.getAnnotation(annotation))) {
            return true;
        }
        for (Field field : node.getClass().getFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            Object value = field.get(node);
            if (value instanceof Node child && hasUseAnnotation(child, name, annotation, seen)) return true;
            if (value instanceof Iterable<?> children) {
                for (Object child : children) if (child instanceof Node childNode
                        && hasUseAnnotation(childNode, name, annotation, seen)) return true;
            }
        }
        return false;
    }

    private static void collectScalarTargets(Node node, List<OperatorNode> found) {
        if (node instanceof OperatorNode operator && "$".equals(operator.operator)) found.add(operator);
        else if (node instanceof org.perlonjava.frontend.astnode.ListNode list) {
            for (Node child : list.elements) collectScalarTargets(child, found);
        }
    }

    private record BlockAnalysis(Set<String> names, List<OperatorNode> declarations, Node root) {
        boolean hasAnnotation(String name) {
            return declarations.stream().anyMatch(node -> name.equals(
                    ((org.perlonjava.frontend.astnode.IdentifierNode) node.operand).name)
                    && node.getAnnotation(IntegerOnlyLexicalAnalysis.ANNOTATION) != null);
        }
    }
}
