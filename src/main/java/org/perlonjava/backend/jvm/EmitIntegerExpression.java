package org.perlonjava.backend.jvm;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.astnode.BinaryOperatorNode;
import org.perlonjava.frontend.astnode.IdentifierNode;
import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Native JVM evaluation of small integer expressions.
 *
 * <p>An expression with at least two {@code + - * & | ^ ~ << >>} operators whose
 * leaves are scalar variables and integer literals is emitted twice: a guarded
 * native path and the regular operator path. Each variable is read once and
 * checked by {@link org.perlonjava.runtime.operators.IntegerExpressionFastPath};
 * then the expression is computed with 64-bit arithmetic and boxed once.</p>
 *
 * <p>Arithmetic operators work on signed IVs and are overflow-checked.
 * Bitwise operators work on 64-bit words, as Perl's do outside {@code use
 * integer}: a negative IV operand contributes its two's-complement bits,
 * which is its unsigned cast, and a result with the top bit set is an unsigned
 * value. An arithmetic operand must therefore be a signed IV: a variable
 * holding an unsigned word fails the guard, and a bitwise result with the top
 * bit set leaves the native path. Leaving the native path transfers control
 * to the regular path, which re-reads the variables; reading a qualifying
 * variable has no side effects, so the transfer is not observable.</p>
 */
final class EmitIntegerExpression {

    private static final int MAX_OPERATORS = 16;
    private static final int MAX_VARIABLES = 8;
    private static final Pattern PLAIN_NAME =
            Pattern.compile("[A-Za-z_][A-Za-z_0-9]*(?:::[A-Za-z_][A-Za-z_0-9]*)*");
    private static final String HELPER =
            "org/perlonjava/runtime/operators/IntegerExpressionFastPath";
    private static final String SCALAR =
            "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;";

    private EmitIntegerExpression() {
    }

    /** Variables of a qualifying expression, in first-occurrence order. */
    private static final class Shape {
        final List<String> names = new ArrayList<>();
        final List<Node> variables = new ArrayList<>();
        /** Whether each variable is an operand of an arithmetic operator. */
        final List<Boolean> signed = new ArrayList<>();
        int operators;
    }

    /**
     * Emits {@code expression} in scalar context with a native path, leaving
     * one RuntimeScalar on the stack. Returns false, emitting nothing, when the
     * expression does not qualify.
     */
    static boolean tryEmitValue(EmitterVisitor emitterVisitor, BinaryOperatorNode expression) {
        if (emitterVisitor.ctx.contextType != RuntimeContextType.SCALAR) return false;
        Shape shape = qualify(emitterVisitor, expression, false);
        if (shape == null) return false;

        MethodVisitor mv = emitterVisitor.ctx.mv;
        Exits exits = new Exits();
        Label done = new Label();
        boolean noFallback = canSkipFallback(expression, shape);
        emitNative(emitterVisitor, expression, shape, exits);
        String result = isBitwise(expression) ? "wordResult" : "result";
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, result, "(J)" + SCALAR, false);
        if (noFallback) {
            mv.visitLabel(done);
            return true;
        }
        mv.visitJumpInsn(Opcodes.GOTO, done);
        exits.emit(mv);
        emitRegular(emitterVisitor, expression);
        mv.visitLabel(done);
        return true;
    }

    /**
     * Emits {@code target = expression} for a lexical scalar target with a
     * native path, leaving the target on the stack. Returns false, emitting
     * nothing, when the expression does not qualify.
     */
    static boolean tryEmitLexicalAssignment(EmitterVisitor emitterVisitor,
                                            Node target, Node expression) {
        Node root = unwrap(expression);
        if (!(root instanceof BinaryOperatorNode binary)) return false;
        Shape shape = qualify(emitterVisitor, binary, true);
        if (shape == null) return false;

        EmitterContext ctx = emitterVisitor.ctx;
        MethodVisitor mv = ctx.mv;
        target.accept(emitterVisitor.with(RuntimeContextType.LVALUE));
        int targetSlot = ctx.symbolTable.allocateLocalVariable();
        mv.visitVarInsn(Opcodes.ASTORE, targetSlot);

        Exits exits = new Exits();
        Label done = new Label();
        boolean noFallback = canSkipFallback(binary, shape);
        emitNative(emitterVisitor, binary, shape, exits);
        mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
        mv.visitInsn(Opcodes.DUP_X2);
        mv.visitInsn(Opcodes.POP);
        String assign = isBitwise(binary) ? "assignWord" : "assign";
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, assign, "(" + SCALAR + "J)" + SCALAR, false);
        if (noFallback) {
            mv.visitLabel(done);
            return true;
        }
        mv.visitJumpInsn(Opcodes.GOTO, done);
        exits.emit(mv);
        mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
        emitRegular(emitterVisitor.with(RuntimeContextType.SCALAR), binary);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "set",
                "(" + SCALAR + ")" + SCALAR, false);
        mv.visitLabel(done);
        return true;
    }

    private static void emitRegular(EmitterVisitor emitterVisitor, BinaryOperatorNode expression) {
        JavaClassInfo info = emitterVisitor.ctx.javaClassInfo;
        info.integerExpressionFallbackDepth++;
        try {
            expression.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        } finally {
            info.integerExpressionFallbackDepth--;
        }
    }

    /**
     * Transfers from the native path to the regular path. A transfer made with
     * {@code d} native longs on the operand stack enters at {@code at(d)},
     * which pops them; all native stack values are longs.
     */
    private static final class Exits {
        private final List<Label> byDepth = new ArrayList<>();

        Label at(int depth) {
            while (byDepth.size() <= depth) byDepth.add(new Label());
            return byDepth.get(depth);
        }

        /** Emits the pop chain; the regular path must follow immediately. */
        void emit(MethodVisitor mv) {
            for (int depth = byDepth.size() - 1; depth > 0; depth--) {
                mv.visitLabel(byDepth.get(depth));
                mv.visitInsn(Opcodes.POP2);
            }
            mv.visitLabel(at(0));
        }
    }

    /**
     * Reads and guards the variables, then computes the expression, leaving
     * its long result (a signed IV, or a word for a bitwise root) on the stack
     * unless control transfers to an exit.
     */
    private static void emitNative(EmitterVisitor emitterVisitor, BinaryOperatorNode expression,
                                   Shape shape, Exits exits) {
        EmitterContext ctx = emitterVisitor.ctx;
        MethodVisitor mv = ctx.mv;
        EmitterVisitor scalarVisitor = emitterVisitor.with(RuntimeContextType.SCALAR);
        int count = shape.variables.size();
        int[] scalarSlots = new int[count];
        for (int i = 0; i < count; i++) {
            shape.variables.get(i).accept(scalarVisitor);
            scalarSlots[i] = ctx.symbolTable.allocateLocalVariable();
            mv.visitVarInsn(Opcodes.ASTORE, scalarSlots[i]);
        }
        for (int i = 0; i < count; i++) {
            Node variable = shape.variables.get(i);
            boolean knownPlain = shape.signed.get(i)
                    ? Boolean.TRUE.equals(variable.getAnnotation(
                            org.perlonjava.frontend.analysis.IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_SIGNED_USE))
                    : Boolean.TRUE.equals(variable.getAnnotation(
                            org.perlonjava.frontend.analysis.IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_WORD_USE));
            if (knownPlain) continue;
            mv.visitVarInsn(Opcodes.ALOAD, scalarSlots[i]);
            String guard = shape.signed.get(i) ? "isPlainInteger" : "isPlainIntegerWord";
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, guard, "(" + SCALAR + ")Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, exits.at(0));
        }
        if (isBitwise(expression)) {
            emitWord(mv, expression, shape, scalarSlots, exits, 0);
        } else {
            emitSigned(mv, expression, shape, scalarSlots, exits, 0);
        }
    }

    /** Pushes the signed IV value of {@code node}; {@code depth} longs are below it. */
    private static void emitSigned(MethodVisitor mv, Node node, Shape shape, int[] scalarSlots,
                                   Exits exits, int depth) {
        Node operand = unwrap(node);
        if (isBitwise(operand)) {
            emitWord(mv, operand, shape, scalarSlots, exits, depth);
            // A word with the top bit set is an unsigned value beyond IV range.
            mv.visitInsn(Opcodes.DUP2);
            mv.visitInsn(Opcodes.LCONST_0);
            mv.visitInsn(Opcodes.LCMP);
            mv.visitJumpInsn(Opcodes.IFLT, exits.at(depth + 1));
            return;
        }
        if (!(operand instanceof BinaryOperatorNode binary)) {
            emitLeaf(mv, operand, shape, scalarSlots);
            return;
        }
        emitSigned(mv, binary.left, shape, scalarSlots, exits, depth);
        emitSigned(mv, binary.right, shape, scalarSlots, exits, depth + 1);
        String method = switch (binary.operator) {
            case "+" -> "add";
            case "-" -> "subtract";
            case "*" -> "multiply";
            default -> throw new IllegalStateException("unsupported operator " + binary.operator);
        };
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, method, "(JJ)J", false);
        mv.visitInsn(Opcodes.DUP2);
        mv.visitLdcInsn(Long.MIN_VALUE);
        mv.visitInsn(Opcodes.LCMP);
        mv.visitJumpInsn(Opcodes.IFEQ, exits.at(depth + 1));
    }

    /** Pushes the 64-bit word value of {@code node}; {@code depth} longs are below it. */
    private static void emitWord(MethodVisitor mv, Node node, Shape shape, int[] scalarSlots,
                                 Exits exits, int depth) {
        Node operand = unwrap(node);
        if (operand instanceof OperatorNode complement && complement.operator.equals("~")) {
            emitWord(mv, complement.operand, shape, scalarSlots, exits, depth);
            mv.visitLdcInsn(-1L);
            mv.visitInsn(Opcodes.LXOR);
            return;
        }
        if (!(operand instanceof BinaryOperatorNode binary)) {
            emitLeaf(mv, operand, shape, scalarSlots);
            return;
        }
        if (isShift(binary.operator)) {
            emitWord(mv, binary.left, shape, scalarSlots, exits, depth);
            emitSigned(mv, binary.right, shape, scalarSlots, exits, depth + 1);

            // Negative counts reverse direction in Perl, while counts of 64
            // or more produce zero. Those cases use the regular operator path.
            if (!safeShiftCount(binary.right)) {
                mv.visitInsn(Opcodes.DUP2);
                mv.visitInsn(Opcodes.LCONST_0);
                mv.visitInsn(Opcodes.LCMP);
                mv.visitJumpInsn(Opcodes.IFLT, exits.at(depth + 2));
                mv.visitInsn(Opcodes.DUP2);
                mv.visitLdcInsn(64L);
                mv.visitInsn(Opcodes.LCMP);
                mv.visitJumpInsn(Opcodes.IFGE, exits.at(depth + 2));
            }
            mv.visitInsn(Opcodes.L2I);
            mv.visitInsn(binary.operator.equals("<<")
                    ? Opcodes.LSHL : Opcodes.LUSHR);
            return;
        }
        if (!isBitwise(binary)) {
            // An IV's two's-complement bits are its unsigned cast.
            emitSigned(mv, binary, shape, scalarSlots, exits, depth);
            return;
        }
        emitWord(mv, binary.left, shape, scalarSlots, exits, depth);
        emitWord(mv, binary.right, shape, scalarSlots, exits, depth + 1);
        mv.visitInsn(switch (binary.operator) {
            case "&", "binary&" -> Opcodes.LAND;
            case "|", "binary|" -> Opcodes.LOR;
            case "^", "binary^" -> Opcodes.LXOR;
            default -> throw new IllegalStateException("unsupported operator " + binary.operator);
        });
    }

    /** Pushes a literal, or a variable's IV or word bits. */
    private static void emitLeaf(MethodVisitor mv, Node leaf, Shape shape, int[] scalarSlots) {
        if (leaf instanceof NumberNode number) {
            mv.visitLdcInsn(literalValue(number));
            return;
        }
        String name = ((IdentifierNode) ((OperatorNode) leaf).operand).name;
        mv.visitVarInsn(Opcodes.ALOAD, scalarSlots[shape.names.indexOf(name)]);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, "wordValue", "(" + SCALAR + ")J", false);
    }

    private static Shape qualify(EmitterVisitor emitterVisitor, BinaryOperatorNode expression,
                                 boolean allowSingleOperator) {
        if (emitterVisitor.ctx.javaClassInfo.integerExpressionFallbackDepth > 0) return null;
        if (emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER)) return null;
        Shape shape = new Shape();
        if (!collect(expression, shape, !isBitwise(expression))) return null;
        return shape.operators >= (allowSingleOperator ? 1 : 2) ? shape : null;
    }

    /** {@code signed} says whether the node's value is an arithmetic operand. */
    private static boolean collect(Node node, Shape shape, boolean signed) {
        Node operand = unwrap(node);
        if (operand instanceof BinaryOperatorNode binary) {
            if (!isSupported(binary.operator)) return false;
            // `use integer` has its own wrapping and signed semantics.
            Object useInteger = binary.getAnnotation("useInteger");
            if (useInteger != null && !Boolean.FALSE.equals(useInteger)) return false;
            if (++shape.operators > MAX_OPERATORS) return false;
            if (isShift(binary.operator)) {
                return collect(binary.left, shape, false)
                        && collect(binary.right, shape, true);
            }
            boolean operandsSigned = !isBitwise(binary);
            return collect(binary.left, shape, operandsSigned)
                    && collect(binary.right, shape, operandsSigned);
        }
        if (operand instanceof OperatorNode complement && complement.operator.equals("~")) {
            if (++shape.operators > MAX_OPERATORS) return false;
            return collect(complement.operand, shape, false);
        }
        if (operand instanceof NumberNode number) {
            return literalValue(number) != null;
        }
        if (operand instanceof OperatorNode variable
                && variable.operator.equals("$")
                && variable.operand instanceof IdentifierNode identifier
                && PLAIN_NAME.matcher(identifier.name).matches()) {
            int index = shape.names.indexOf(identifier.name);
            if (index < 0) {
                if (shape.names.size() >= MAX_VARIABLES) return false;
                shape.names.add(identifier.name);
                shape.variables.add(variable);
                shape.signed.add(signed);
            } else if (signed) {
                shape.signed.set(index, true);
            }
            return true;
        }
        return false;
    }

    private static Node unwrap(Node node) {
        while (node instanceof ListNode list && list.elements.size() == 1) {
            node = list.elements.getFirst();
        }
        return node;
    }

    /** Whether the node's value is a word: a bitwise operator or complement. */
    private static boolean isBitwise(Node node) {
        Node operand = unwrap(node);
        if (operand instanceof BinaryOperatorNode binary) return isBitwiseOperator(binary.operator);
        return operand instanceof OperatorNode complement && complement.operator.equals("~");
    }

    /** A non-negative decimal integer literal in signed 64-bit range, else null. */
    private static Long literalValue(NumberNode number) {
        String text = number.value.replace("_", "");
        if (text.isEmpty() || text.length() > 19) return null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isSupported(String operator) {
        return switch (operator) {
            case "+", "-", "*" -> true;
            default -> isBitwiseOperator(operator);
        };
    }

    private static boolean isBitwiseOperator(String operator) {
        return switch (operator) {
            case "&", "|", "^", "binary&", "binary|", "binary^", "<<", ">>" -> true;
            default -> false;
        };
    }

    private static boolean isShift(String operator) {
        return operator.equals("<<") || operator.equals(">>");
    }

    private static boolean canSkipFallback(Node expression, Shape shape) {
        if (!isSafeBitwiseValue(expression)) return false;
        for (int i = 0; i < shape.variables.size(); i++) {
            Node variable = shape.variables.get(i);
            boolean knownPlain = shape.signed.get(i)
                    ? Boolean.TRUE.equals(variable.getAnnotation(
                            org.perlonjava.frontend.analysis.IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_SIGNED_USE))
                    : Boolean.TRUE.equals(variable.getAnnotation(
                            org.perlonjava.frontend.analysis.IntegerOnlyLexicalAnalysis.KNOWN_PLAIN_WORD_USE));
            if (!knownPlain) return false;
        }
        return true;
    }

    private static boolean isSafeBitwiseValue(Node node) {
        Node operand = unwrap(node);
        if (operand instanceof NumberNode) return literalValue((NumberNode) operand) != null;
        if (operand instanceof OperatorNode variable) {
            return variable.operator.equals("~")
                    ? isSafeBitwiseValue(variable.operand)
                    : variable.operator.equals("$") && variable.operand instanceof IdentifierNode;
        }
        if (!(operand instanceof BinaryOperatorNode binary)) return false;
        if (isBitwiseOperator(binary.operator) && !isShift(binary.operator)) {
            return isSafeBitwiseValue(binary.left) && isSafeBitwiseValue(binary.right);
        }
        return isShift(binary.operator)
                && isSafeBitwiseValue(binary.left) && safeShiftCount(binary.right);
    }

    private static boolean safeShiftCount(Node node) {
        Node operand = unwrap(node);
        if (!(operand instanceof NumberNode number)) return false;
        Long count = literalValue(number);
        return count != null && count >= 0 && count < 64;
    }
}
