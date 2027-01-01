package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.BooleanCallContext;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;

import static org.perlonjava.backend.jvm.EmitSubroutine.handleSelfCallOperator;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_REFS;

import java.util.concurrent.atomic.AtomicInteger;

public class Dereference {

    public static void markStoreTargetDereferences(Node node) {
        if (!(node instanceof BinaryOperatorNode access)) return;
        boolean dereference = access.operator.equals("->")
                && (access.right instanceof HashLiteralNode
                    || access.right instanceof ArrayLiteralNode)
                || access.operator.equals("{") && access.right instanceof HashLiteralNode
                || access.operator.equals("[") && access.right instanceof ArrayLiteralNode;
        if (!dereference) return;
        access.setAnnotation("autovivificationStoreTarget", true);
        if (access.left instanceof BinaryOperatorNode intermediate) {
            intermediate.setAnnotation("autovivificationStoreIntermediate", true);
        }
        markStoreTargetDereferences(access.left);
    }
    // Callsite ID counter for inline method caching (unique across all compilations)
    private static final AtomicInteger nextMethodCallsiteId = new AtomicInteger(0);

    private static void pushArrowCallContext(
            EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        emitterVisitor.pushCallContext(BooleanCallContext.callContext(
                node, emitterVisitor.ctx.contextType));
    }
    
    /**
     * Handles the postfix `[]` operator.
     */
    static void handleArrayElementOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node, String arrayOperation) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleArrayElementOperator " + node + " in context " + emitterVisitor.ctx.contextType);
        EmitterVisitor scalarVisitor =
                emitterVisitor.with(RuntimeContextType.SCALAR); // execute operands in scalar context

        // check if node.left is a `$` or `@` variable - it means we have a RuntimeArray instead of RuntimeScalar
        if (node.left instanceof OperatorNode sigilNode) { // $ @ %
            String sigil = sigilNode.operator;
            if (sigil.equals("$") && sigilNode.operand instanceof IdentifierNode identifierNode) {
                if ("_".equals(identifierNode.name) && "get".equals(arrayOperation)
                        && node.right instanceof ArrayLiteralNode indices
                        && indices.elements.size() == 1
                        && emitterVisitor.ctx.symbolTable.getSymbolEntry("@_") != null
                        && emitterVisitor.ctx.symbolTable.getSymbolEntry("@_").index() == 1) {
                    MethodVisitor mv = emitterVisitor.ctx.mv;
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode", "captureArgumentFrame",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;)Ljava/lang/Object;", false);
                    int frameSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                    boolean pooled = frameSlot >= 0;
                    if (!pooled) frameSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    mv.visitVarInsn(Opcodes.ASTORE, frameSlot);
                    Node index = indices.elements.getFirst();
                    Integer constant = null;
                    if (index instanceof NumberNode number && number.value.indexOf('.') == -1) {
                        try { constant = Integer.valueOf(number.value); }
                        catch (NumberFormatException ignored) { }
                    }
                    if (constant != null) {
                        mv.visitVarInsn(Opcodes.ALOAD, frameSlot);
                        mv.visitLdcInsn(constant);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/RuntimeCode", "getArgumentElement",
                                "(Ljava/lang/Object;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    } else {
                        index.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                        mv.visitVarInsn(Opcodes.ALOAD, frameSlot);
                        mv.visitInsn(Opcodes.SWAP);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/RuntimeCode", "getArgumentElement",
                                "(Ljava/lang/Object;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    }
                    if (pooled) emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                    EmitOperator.handleVoidContextForTied(emitterVisitor);
                    return;
                }
                /*  $a[10]
                 *  BinaryOperatorNode: [
                 *    OperatorNode: $
                 *      IdentifierNode: a
                 *    ArrayLiteralNode:
                 *      NumberNode: 10
                 */
                // Rewrite the variable node from `$` to `@`
                OperatorNode varNode = new OperatorNode("@", identifierNode, sigilNode.tokenIndex);

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) $var[] ");
                varNode.accept(emitterVisitor.with(RuntimeContextType.LIST)); // target - left parameter

                int arraySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArray = arraySlot >= 0;
                if (!pooledArray) {
                    arraySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, arraySlot);

                ArrayLiteralNode right = (ArrayLiteralNode) node.right;
                if (right.elements.size() == 1) {
                    Node elem = right.elements.getFirst();

                    // Special case: numeric literal - use get(int) directly
                    if (elem instanceof NumberNode numberNode && numberNode.value.indexOf('.') == -1) {
                        try {
                            int index = Integer.parseInt(numberNode.value);
                            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                            emitterVisitor.ctx.mv.visitLdcInsn(index);
                            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeArray",
                                    arrayOperation, "(I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                        } catch (NumberFormatException e) {
                            // Fall back to RuntimeScalar if the number is too large
                            elem.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                            emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);
                            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeArray",
                                    arrayOperation, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                        }
                    } else {
                        // Single element but not an integer literal
                        elem.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                        emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeArray",
                                arrayOperation, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    }
                } else {
                    // emit the [0] as a RuntimeList
                    ListNode nodeRight = right.asListNode();
                    nodeRight.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeArray",
                            arrayOperation, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                }

                if (pooledArray) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Only force FETCH for "get" operations - delete/exists can return null
                if (arrayOperation.equals("get")) {
                    EmitOperator.handleVoidContextForTied(emitterVisitor);
                } else {
                    EmitOperator.handleVoidContext(emitterVisitor);
                }
                return;
            }
            if (sigil.equals("$") && sigilNode.operand instanceof BlockNode) {
                /*  ${$ref->[2]}[10]
                 *  BinaryOperatorNode: [
                 *    OperatorNode: $
                 *      BlockNode: $ref->[2]
                 *    ArrayLiteralNode:
                 *      NumberNode: 10
                 *
                 * In Perl, ${EXPR}[index] does NOT call scalarDeref on EXPR.
                 * Instead, it evaluates EXPR and applies the subscript directly.
                 * This allows ${$aref}[0] to work even though ${$aref} alone would fail.
                 */
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) ${BLOCK}[] ");

                // Evaluate the block expression to get a RuntimeScalar (might be array/hash ref)
                sigilNode.operand.accept(scalarVisitor);

                int baseSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledBase = baseSlot >= 0;
                if (!pooledBase) {
                    baseSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, baseSlot);

                // Now apply the subscript using arrayDerefGet method
                ArrayLiteralNode right = (ArrayLiteralNode) node.right;
                if (right.elements.size() == 1) {
                    Node elem = right.elements.getFirst();
                    elem.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, baseSlot);
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);
                    // Check strict refs at compile time
                    if (emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_STRICT_REFS)) {
                        String methodName = switch (arrayOperation) {
                            case "get" -> "arrayDerefGet";
                            case "getForStore" -> "arrayDerefGetForStore";
                            case "delete" -> "arrayDerefDelete";
                            case "deleteLocal" -> "arrayDerefDeleteLocal";
                            case "exists" -> "arrayDerefExists";
                            default ->
                                    throw new PerlCompilerException(node.tokenIndex, "Not implemented: array operation: " + arrayOperation, emitterVisitor.ctx.errorUtil);
                        };
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                methodName, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    } else {
                        String methodName = switch (arrayOperation) {
                            case "get" -> "arrayDerefGetNonStrict";
                            case "getForStore" -> "arrayDerefGetForStoreNonStrict";
                            case "delete" -> "arrayDerefDeleteNonStrict";
                            case "deleteLocal" -> "arrayDerefDeleteLocalNonStrict";
                            case "exists" -> "arrayDerefExistsNonStrict";
                            default ->
                                    throw new PerlCompilerException(node.tokenIndex, "Not implemented: array operation: " + arrayOperation, emitterVisitor.ctx.errorUtil);
                        };
                        // Push current package for non-strict symbolic reference resolution
                        emitterVisitor.pushCurrentPackage();
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                methodName, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    }

                    if (pooledBase) {
                        emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                    }

                    // Force FETCH for tied variables in void context (single-element access only)
                    EmitOperator.handleVoidContextForTied(emitterVisitor);
                    return;
                } else {
                    // Multiple indices - use slice
                    ListNode nodeRight = right.asListNode();
                    nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, baseSlot);
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "arrayDerefGetSlice", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);

                    // Handle context conversion
                    if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeList",
                                "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                        emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
                    }

                    if (pooledBase) {
                        emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                    }

                    return;
                }
            }
            if (sigil.equals("@")) {
                /*  @a[10, 20]
                 *  BinaryOperatorNode: [
                 *    OperatorNode: @
                 *      IdentifierNode: a
                 *    ArrayLiteralNode:
                 *      NumberNode: 10
                 *      NumberNode: 20
                 */
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) @var[] ");
                sigilNode.accept(emitterVisitor.with(RuntimeContextType.LIST)); // target - left parameter

                int arraySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArray = arraySlot >= 0;
                if (!pooledArray) {
                    arraySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, arraySlot);

                // emit the [10, 20] as a RuntimeList
                ListNode nodeRight = ((ArrayLiteralNode) node.right).asListNode();
                nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));

                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);

                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeArray",
                        arrayOperation + "Slice", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);

                if (pooledArray) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Handle context conversion for array slices
                if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                    // Convert RuntimeList to RuntimeScalar (Perl scalar slice semantics = last element or undef)
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeList",
                            "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
                }
                return;
            }

            if (sigil.equals("%") && sigilNode.operand instanceof IdentifierNode
                    && (arrayOperation.equals("get") || arrayOperation.equals("delete"))) {
                /*  %a[10, 20] - get/delete key-value slice of array
                 *  BinaryOperatorNode: [
                 *    OperatorNode: %
                 *      IdentifierNode: a
                 *    ArrayLiteralNode:
                 *      NumberNode: 10
                 *      NumberNode: 20
                 */
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) %array[] ");

                emitKeyValueArraySliceScalarWarning(emitterVisitor, node, sigilNode);

                // Rewrite variable from % to @ to get the array
                OperatorNode varNode = new OperatorNode("@", sigilNode.operand, sigilNode.tokenIndex);
                varNode.accept(emitterVisitor.with(RuntimeContextType.LIST)); // target - left parameter

                int arraySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArray = arraySlot >= 0;
                if (!pooledArray) {
                    arraySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, arraySlot);

                // emit the [10, 20] as a RuntimeList
                ListNode nodeRight = ((ArrayLiteralNode) node.right).asListNode();
                nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));

                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);

                // Call the appropriate method based on operation
                String methodName = arrayOperation.equals("delete") ? "deleteKeyValueSlice"
                        : Boolean.TRUE.equals(node.getAnnotation("foreachSource"))
                                ? "getSlice" : "getKeyValueSlice";
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeArray",
                        methodName, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);

                if (pooledArray) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Handle context conversion for array kv-slices
                if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeList",
                            "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
                }
                return;
            }

            if (sigil.equals("%") && arrayOperation.equals("get")) {
                /*  $aref->%[1, 7, 3]
                 *  BinaryOperatorNode: [
                 *    OperatorNode: %
                 *      OperatorNode: $
                 *        IdentifierNode: aref
                 *    ArrayLiteralNode:
                 *      NumberNode: 1
                 *      NumberNode: 7
                 *      NumberNode: 3
                 *
                 * Perl index/value slice: returns alternating index and value.
                 */

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) %var[] ");

                // Evaluate base as scalar (array reference)
                sigilNode.operand.accept(scalarVisitor);

                int baseSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledBase = baseSlot >= 0;
                if (!pooledBase) {
                    baseSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, baseSlot);

                // Build list of alternating index/value pairs
                emitterVisitor.ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                emitterVisitor.ctx.mv.visitInsn(Opcodes.DUP);
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "<init>", "()V", false);

                int outSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledOut = outSlot >= 0;
                if (!pooledOut) {
                    outSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, outSlot);

                ArrayLiteralNode right = (ArrayLiteralNode) node.right;
                int idxSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledIdx = idxSlot >= 0;
                if (!pooledIdx) {
                    idxSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }

                for (Node elem : right.elements) {
                    // Evaluate index scalar
                    elem.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, idxSlot);

                    // out.add(index)
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, outSlot);
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, idxSlot);
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeList",
                            "add", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);

                    // out.add(base.arrayDerefGet(index))
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, outSlot);
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, baseSlot);
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, idxSlot);
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "arrayDerefGet",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeList",
                            "add", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
                }

                if (pooledIdx) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Load result
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, outSlot);

                if (pooledOut) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
                if (pooledBase) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Context conversion
                if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeList",
                            "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
                }
                return;
            }
        }
        if (node.left instanceof ListNode list
                || node.left instanceof BinaryOperatorNode call && call.operator.equals("(")) { // ("a","b","c")[2], (call())[2]
            // Use proper list slice semantics: evaluate list, then slice
            // This differs from array dereference because empty list returns empty, not undef
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) (list)[indices] - list slice");
            
            // Evaluate the list-producing expression in list context.
            node.left.accept(emitterVisitor.with(RuntimeContextType.LIST));
            
            // Convert to RuntimeList if not already (handles RuntimeScalar case)
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                    "getList",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            
            // Save the list to a local variable before evaluating indices.
            // This is necessary because indices may contain function calls that
            // generate complex bytecode with exception handlers, and the JVM
            // verifier requires consistent stack heights at merge points.
            int listVar = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, listVar);
            
            // Evaluate the indices
            ListNode indices = ((ArrayLiteralNode) node.right).asListNode();
            indices.accept(emitterVisitor.with(RuntimeContextType.LIST));
            
            // Save indices to local variable too
            int indicesVar = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, indicesVar);
            
            // Load list and indices back, call RuntimeList.getSlice(indices)
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, listVar);
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, indicesVar);
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "getSlice",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            
            // Handle context conversion
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
            }
            return;
        }

        // For function calls and other expressions: (func())[index]
        // We need to use list slice semantics to handle empty lists correctly.
        // However, this should NOT apply to chained dereferences like $matrix[1][0]
        // where the first [1] returns a scalar (array reference) and the second
        // [0] should dereference it.
        // 
        // List slice semantics apply when:
        // 1. The left side is a ListNode (literal list) - handled above
        // 2. The left side is a parenthesized function call (wantarray context)
        //
        // For now, we use the old transformation to ->[] for non-ListNode cases,
        // as most cases are array dereferences, not list slices.
        // TODO: Properly detect when the left side is a list-returning expression
        //       vs. a scalar-returning expression.

        // default: call `->[]`
        BinaryOperatorNode refNode = new BinaryOperatorNode("->", node.left, node.right, node.tokenIndex);
        refNode.accept(emitterVisitor);
    }

    /**
     * Handles the postfix `{}` node.
     * <p>
     * hashOperation is one of: "get", "delete", "exists"
     */
    public static void handleHashElementOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node, String hashOperation) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleHashElementOperator " + node + " in context " + emitterVisitor.ctx.contextType);
        if ("get".equals(hashOperation)
                && Boolean.TRUE.equals(node.getAnnotation("existsChain"))) {
            hashOperation = "getForExists";
        } else if ("get".equals(hashOperation)
                && Boolean.TRUE.equals(node.getAnnotation("deleteChain"))) {
            hashOperation = "getForDelete";
        } else if ("get".equals(hashOperation)
                && node.getBooleanAnnotation("autovivificationStoreIntermediate")) {
            hashOperation = "getForStoreIntermediate";
        } else if ("get".equals(hashOperation)
                && (emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE
                    || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE_LIST)) {
            hashOperation = "getForLocal";
        }
        EmitterVisitor scalarVisitor =
                emitterVisitor.with(RuntimeContextType.SCALAR); // execute operands in scalar context

        // check if node.left is a `$` or `@` variable
        if (node.left instanceof OperatorNode sigilNode) { // $ @ %
            String sigil = sigilNode.operator;
            if (sigil.equals("$") && sigilNode.operand instanceof IdentifierNode identifierNode) {
                /*  $a{"a"}
                 *  BinaryOperatorNode: {
                 *    OperatorNode: $
                 *      IdentifierNode: a
                 *    ArrayLiteralNode:
                 *      StringNode: a
                 */

                // Rewrite the variable node from `$` to `%`
                OperatorNode varNode = new OperatorNode("%", identifierNode, sigilNode.tokenIndex);

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) $var{} ");
                varNode.accept(emitterVisitor.with(RuntimeContextType.LIST)); // target - left parameter

                int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledLeft = leftSlot >= 0;
                if (!pooledLeft) {
                    leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

                // emit the {x} as a RuntimeList
                ListNode nodeRight = ((HashLiteralNode) node.right).asListNode();

                Node nodeZero = nodeRight.elements.getFirst();
                if (nodeRight.elements.size() == 1 && nodeZero instanceof IdentifierNode) {
                    // Convert IdentifierNode to StringNode:  {a} to {"a"}
                    nodeRight.elements.set(0, new StringNode(((IdentifierNode) nodeZero).name, ((IdentifierNode) nodeZero).tokenIndex));
                    nodeZero = nodeRight.elements.getFirst(); // Update nodeZero to the new StringNode
                }

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) $var{}  autoquote " + node.right);

                // Optimization: if there's only one element and it's a string literal
                if (nodeRight.elements.size() == 1 && nodeZero instanceof StringNode) {
                    // Special case: string literal - use get(String) directly
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
                    emitterVisitor.ctx.mv.visitLdcInsn(((StringNode) nodeZero).value);
                    boolean contextualDelete = hashOperation.equals("delete");
                    if (contextualDelete) {
                        emitterVisitor.pushCallContext();
                    }
                    String interpolationHashName = (String) node.getAnnotation("stringInterpolationHashName");
                    boolean interpolationGet = interpolationHashName != null && hashOperation.equals("get");
                    if (interpolationGet) {
                        emitterVisitor.ctx.mv.visitLdcInsn(interpolationHashName);
                    }
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeHash",
                            interpolationGet ? "getForStringInterpolation"
                                    : contextualDelete ? "deleteInContext"
                                    : Boolean.TRUE.equals(node.getAnnotation("existsChain"))
                                            ? "getForExists"
                                    : Boolean.TRUE.equals(node.getAnnotation("foreachSource"))
                                            ? "getForForeach" : hashOperation,
                            interpolationGet
                                    ? "(Ljava/lang/String;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                    : contextualDelete
                                            ? "(Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                            : "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                } else if (nodeRight.elements.size() == 1) {
                    // Single element but not a string literal
                    Node elem = nodeRight.elements.getFirst();
                    elem.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

                    int keySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                    boolean pooledKey = keySlot >= 0;
                    if (!pooledKey) {
                        keySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    }
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, keySlot);

                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, keySlot);
                    boolean contextualDelete = hashOperation.equals("delete");
                    if (contextualDelete) {
                        emitterVisitor.pushCallContext();
                    }
                    String interpolationHashName = (String) node.getAnnotation("stringInterpolationHashName");
                    boolean interpolationGet = interpolationHashName != null && hashOperation.equals("get");
                    if (interpolationGet) {
                        emitterVisitor.ctx.mv.visitLdcInsn(interpolationHashName);
                    }
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeHash",
                            interpolationGet ? "getForStringInterpolation"
                                    : contextualDelete ? "deleteInContext"
                                    : Boolean.TRUE.equals(node.getAnnotation("existsChain"))
                                            ? "getForExists"
                                    : Boolean.TRUE.equals(node.getAnnotation("foreachSource"))
                                            ? "getForForeach" : hashOperation,
                            interpolationGet
                                    ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                    : contextualDelete
                                            ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                            : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);

                    if (pooledKey) {
                        emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                    }
                } else {
                    // Multiple elements: join them with $; (SUBSEP)
                    // Get the $; global variable (SUBSEP)
                    emitterVisitor.ctx.mv.visitLdcInsn("main::;");
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "getGlobalVariable", "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);

                    int sepSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                    boolean pooledSep = sepSlot >= 0;
                    if (!pooledSep) {
                        sepSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    }
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, sepSlot);

                    // Emit the list of elements
                    nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, sepSlot);
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);
                    // Call join(separator, list)
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/operators/StringOperators",
                            "join", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    // Use the joined string as the hash key
                    emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeHash",
                            hashOperation, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);

                    if (pooledSep) {
                        emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                    }
                }

                if (pooledLeft) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Only force FETCH for "get" operations - delete/exists can return null
                if (hashOperation.equals("get")) {
                    EmitOperator.handleVoidContextForTied(emitterVisitor);
                } else {
                    EmitOperator.handleVoidContext(emitterVisitor);
                }
                return;
            }
            if (sigil.equals("$") && sigilNode.operand instanceof BlockNode) {
                /*  ${$ref->{key}}{"key2"}
                 *  BinaryOperatorNode: {
                 *    OperatorNode: $
                 *      BlockNode: $ref->{key}
                 *    HashLiteralNode:
                 *      StringNode: "key2"
                 *
                 * In Perl, ${EXPR}{key} does NOT call scalarDeref on EXPR.
                 * Instead, it evaluates EXPR and applies the subscript directly.
                 * This allows ${$href}{key} to work even though ${$href} alone would fail.
                 */
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) ${BLOCK}{} ");

                // Evaluate the block expression to get a RuntimeScalar (might be array/hash ref)
                sigilNode.operand.accept(scalarVisitor);

                // Now apply the subscript using hashDerefGet method
                ListNode nodeRight = ((HashLiteralNode) node.right).asListNode();

                Node nodeZero = nodeRight.elements.getFirst();
                if (nodeRight.elements.size() == 1 && nodeZero instanceof IdentifierNode) {
                    // Convert IdentifierNode to StringNode:  {a} to {"a"}
                    nodeRight.elements.set(0, new StringNode(((IdentifierNode) nodeZero).name, ((IdentifierNode) nodeZero).tokenIndex));
                    nodeZero = nodeRight.elements.getFirst();
                }

                // Apply hash subscript
                if (nodeRight.elements.size() == 1) {
                    // Single element
                    Node elem = nodeRight.elements.getFirst();
                    elem.accept(scalarVisitor);
                    if (emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(HINT_STRICT_REFS)) {
                        // Use strict version (throws error on symbolic references)
                        String methodName = switch (hashOperation) {
                            case "get" -> "hashDerefGet";
                            case "getForExists" -> "hashDerefGetForExists";
                            case "getForDelete" -> "hashDerefGetForDelete";
                            case "getForStoreIntermediate" -> "hashDerefGetForStoreIntermediate";
                            case "getForLocal" -> "hashDerefGetForLocal";
                            case "delete" -> "hashDerefDeleteInContext";
                            case "exists" -> "hashDerefExists";
                            default ->
                                    throw new PerlCompilerException(node.tokenIndex, "Not implemented: hash operation: " + hashOperation, emitterVisitor.ctx.errorUtil);
                        };
                        if (hashOperation.equals("delete")) {
                            emitterVisitor.pushCallContext();
                        }
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                methodName, hashOperation.equals("delete")
                                        ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                        : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    } else {
                        // Use non-strict version (allows symbolic references)
                        String methodName = switch (hashOperation) {
                            case "get" -> "hashDerefGetNonStrict";
                            case "getForExists" -> "hashDerefGetForExistsNonStrict";
                            case "getForDelete" -> "hashDerefGetForDeleteNonStrict";
                            case "getForStoreIntermediate" -> "hashDerefGetForStoreIntermediateNonStrict";
                            case "getForLocal" -> "hashDerefGetForLocalNonStrict";
                            case "delete" -> "hashDerefDeleteInContextNonStrict";
                            case "exists" -> "hashDerefExistsNonStrict";
                            default ->
                                    throw new PerlCompilerException(node.tokenIndex, "Not implemented: hash operation: " + hashOperation, emitterVisitor.ctx.errorUtil);
                        };
                        emitterVisitor.pushCurrentPackage();
                        if (hashOperation.equals("delete")) {
                            emitterVisitor.pushCallContext();
                        }
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                methodName, hashOperation.equals("delete")
                                        ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                        : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    }
                } else {
                    // Multiple elements - this is a hash slice, but that's not commonly used with ${}
                    // For now, handle it like the regular case by joining with SUBSEP
                    emitterVisitor.ctx.mv.visitLdcInsn("main::;");
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "getGlobalVariable", "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/operators/StringOperators",
                            "join", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    if (emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(HINT_STRICT_REFS)) {
                        // Use strict version (throws error on symbolic references)
                        String methodName = switch (hashOperation) {
                            case "get" -> "hashDerefGet";
                            case "getForExists" -> "hashDerefGetForExists";
                            case "getForDelete" -> "hashDerefGetForDelete";
                            case "getForLocal" -> "hashDerefGetForLocal";
                            case "delete" -> "hashDerefDeleteInContext";
                            case "exists" -> "hashDerefExists";
                            default ->
                                    throw new PerlCompilerException(node.tokenIndex, "Not implemented: hash operation: " + hashOperation, emitterVisitor.ctx.errorUtil);
                        };
                        if (hashOperation.equals("delete")) {
                            emitterVisitor.pushCallContext();
                        }
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                methodName, hashOperation.equals("delete")
                                        ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                        : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    } else {
                        // Use non-strict version (allows symbolic references)
                        String methodName = switch (hashOperation) {
                            case "get" -> "hashDerefGetNonStrict";
                            case "getForExists" -> "hashDerefGetForExistsNonStrict";
                            case "getForDelete" -> "hashDerefGetForDeleteNonStrict";
                            case "getForLocal" -> "hashDerefGetForLocalNonStrict";
                            case "delete" -> "hashDerefDeleteInContextNonStrict";
                            case "exists" -> "hashDerefExistsNonStrict";
                            default ->
                                    throw new PerlCompilerException(node.tokenIndex, "Not implemented: hash operation: " + hashOperation, emitterVisitor.ctx.errorUtil);
                        };
                        emitterVisitor.pushCurrentPackage();
                        if (hashOperation.equals("delete")) {
                            emitterVisitor.pushCallContext();
                        }
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                methodName, hashOperation.equals("delete")
                                        ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                        : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    }
                }

                EmitOperator.handleVoidContextForTied(emitterVisitor);
                return;
            }
            if (sigil.equals("@")) {
                /*  @a{"a", "b"}
                 *  BinaryOperatorNode: {
                 *    OperatorNode: @
                 *      IdentifierNode: a
                 *    ArrayLiteralNode:
                 *      StringNode: a
                 *      StringNode: b
                 */
                // Rewrite the variable node from `@` to `%`
                OperatorNode varNode = new OperatorNode("%", sigilNode.operand, sigilNode.tokenIndex);
                varNode.setAnnotation("autovivificationHashSliceSource", true);
                varNode.setAnnotation("autovivificationHashSliceStore",
                        emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE
                                || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE_LIST
                                || node.getBooleanAnnotation("autovivificationStoreTarget"));

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) @var{} " + varNode);
                varNode.accept(emitterVisitor.with(RuntimeContextType.LIST)); // target - left parameter

                int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledLeft = leftSlot >= 0;
                if (!pooledLeft) {
                    leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

                // emit the {x} as a RuntimeList
                ListNode nodeRight = ((HashLiteralNode) node.right).asListNode();
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) @var{} as listNode: " + nodeRight);

                if (!nodeRight.elements.isEmpty()) {
                    Node nodeZero = nodeRight.elements.getFirst();
                    if (nodeRight.elements.size() == 1 && nodeZero instanceof IdentifierNode) {
                        // Convert IdentifierNode to StringNode:  {a} to {"a"}
                        nodeRight.elements.set(0, new StringNode(((IdentifierNode) nodeZero).name, ((IdentifierNode) nodeZero).tokenIndex));
                    }
                }

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) $var{}  autoquote " + node.right);
                nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));

                int keyListSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledKeyList = keyListSlot >= 0;
                if (!pooledKeyList) {
                    keyListSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, keyListSlot);

                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, keyListSlot);
                if (hashOperation.equals("delete")) {
                    emitterVisitor.pushCallContext();
                }

                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeHash",
                        hashOperation.equals("delete") ? "deleteSliceInContext" : hashOperation + "Slice",
                        hashOperation.equals("delete")
                                ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;"
                                : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);

                if (pooledKeyList) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                if (pooledLeft) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Handle context conversion for hash slices
                if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                    // Convert RuntimeList to RuntimeScalar (Perl scalar slice semantics)
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeList",
                            "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
                }
                return;
            }
            if (sigil.equals("%") && (hashOperation.equals("get") || hashOperation.equals("delete"))) {
                /*  %a{"a", "b"} - get/delete key value slice
                 *  BinaryOperatorNode: {
                 *    OperatorNode: %
                 *      IdentifierNode: a
                 *    ArrayLiteralNode:
                 *      StringNode: a
                 *      StringNode: b
                 */
                emitKeyValueHashSliceScalarWarning(emitterVisitor, node, sigilNode);
                // Rewrite the variable node from `%` to `%`
                OperatorNode varNode = new OperatorNode("%", sigilNode.operand, sigilNode.tokenIndex);

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) %var{} " + varNode);
                varNode.accept(emitterVisitor.with(RuntimeContextType.LIST)); // target - left parameter

                int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledLeft = leftSlot >= 0;
                if (!pooledLeft) {
                    leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

                // emit the {x} as a RuntimeList
                ListNode nodeRight = ((HashLiteralNode) node.right).asListNode();
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) %var{} as listNode: " + nodeRight);

                if (!nodeRight.elements.isEmpty()) {
                    Node nodeZero = nodeRight.elements.getFirst();
                    if (nodeRight.elements.size() == 1 && nodeZero instanceof IdentifierNode) {
                        // Convert IdentifierNode to StringNode:  {a} to {"a"}
                        nodeRight.elements.set(0, new StringNode(((IdentifierNode) nodeZero).name, ((IdentifierNode) nodeZero).tokenIndex));
                    }
                }

                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) %var{}  autoquote " + node.right);
                nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));

                int keyListSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledKeyList = keyListSlot >= 0;
                if (!pooledKeyList) {
                    keyListSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, keyListSlot);

                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, keyListSlot);
                if (hashOperation.equals("delete")) {
                    emitterVisitor.pushCallContext();
                }

                // Call the appropriate method based on operation
                String methodName = hashOperation.equals("delete") ? "deleteKeyValueSliceInContext"
                        : Boolean.TRUE.equals(node.getAnnotation("foreachSource"))
                                ? "getSlice" : "getKeyValueSlice";
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeHash",
                        methodName, hashOperation.equals("delete")
                                ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;"
                                : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);

                if (pooledKeyList) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                if (pooledLeft) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                // Handle context conversion for key/value slice
                if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeList",
                            "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
                }
                return;
            }
            if (sigil.equals("*")) {
                /*  *expr{SLOT} - glob slot access (e.g., *{$self}{HASH}, *foo{CODE})
                 *  BinaryOperatorNode: {
                 *    OperatorNode: *
                 *      <expression>
                 *    HashLiteralNode:
                 *      StringNode: "HASH" (or CODE, SCALAR, ARRAY, IO, etc.)
                 *
                 * This is distinct from *expr->{key} (arrow hash deref on glob),
                 * which goes through handleArrowHashDeref instead.
                 */
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) *expr{SLOT} ");

                // Evaluate the entire *expr to get the RuntimeGlob.
                // This uses the existing * sigil handler in EmitVariable, which properly
                // handles bare names (*FOO), variables (*$var), and blocks (*{expr}).
                sigilNode.accept(scalarVisitor);

                // Evaluate the key (slot name)
                ListNode nodeRight = ((HashLiteralNode) node.right).asListNode();
                Node nodeZero = nodeRight.elements.getFirst();
                if (nodeRight.elements.size() == 1 && nodeZero instanceof IdentifierNode) {
                    nodeRight.elements.set(0, new StringNode(((IdentifierNode) nodeZero).name, ((IdentifierNode) nodeZero).tokenIndex));
                    nodeZero = nodeRight.elements.getFirst();
                }

                if (nodeRight.elements.size() == 1) {
                    nodeZero.accept(scalarVisitor);
                } else {
                    // Multiple keys - join with SUBSEP (unusual for glob slot access but handle it)
                    emitterVisitor.ctx.mv.visitLdcInsn("main::;");
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "getGlobalVariable", "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/operators/StringOperators",
                            "join", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                }

                // Call getGlobSlot on the RuntimeGlob
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeGlob", "getGlobSlot",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);

                EmitOperator.handleVoidContext(emitterVisitor);
                return;
            }
        }

        // default: call `->{}`
        BinaryOperatorNode refNode = new BinaryOperatorNode("->", node.left, node.right, node.tokenIndex);
        handleArrowHashDeref(emitterVisitor, refNode, hashOperation);
    }

    /**
     * Handles the `->` operator.
     */
    static void handleArrowOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleArrowOperator " + node + " in context " + emitterVisitor.ctx.contextType);
        EmitterVisitor scalarVisitor =
                emitterVisitor.with(RuntimeContextType.SCALAR); // execute operands in scalar context

        if (node.right instanceof ListNode) { // ->()

            if (node.left instanceof BinaryOperatorNode methodResult
                    && "->".equals(methodResult.operator)
                    && methodResult.left instanceof OperatorNode invocant
                    && "shift".equals(invocant.operator)
                    && methodResult.right instanceof BinaryOperatorNode methodCall
                    && "(".equals(methodCall.operator)) {
                methodResult.setAnnotation("bindMethodCoderef", true);
            }

            BinaryOperatorNode applyNode = new BinaryOperatorNode("(", node.left, node.right, node.tokenIndex);
            applyNode.setAnnotation("indirectArrowCall", true);
            Object callerLineOverride = node.getAnnotation("callerLineTokenOverride");
            if (callerLineOverride instanceof Integer token && token > 0) {
                applyNode.setAnnotation("callerLineTokenOverride", token);
            }
            applyNode.accept(emitterVisitor);

        } else if (node.right instanceof ArrayLiteralNode) { // ->[0]
            handleArrowArrayDeref(emitterVisitor, node, "get");

        } else if (node.right instanceof HashLiteralNode) { // ->{x}
            handleArrowHashDeref(emitterVisitor, node, "get");

        } else {
            // ->method()   ->$method()
            //
            // right is BinaryOperatorNode:"("
            BinaryOperatorNode right = (BinaryOperatorNode) node.right;

            // `object.call(method, arguments, context)`
            Node object = node.left;
            Node method = right.left;
            Node arguments = right.right;

            // Convert class to Stringnode if needed:  Class->method()
            if (object instanceof IdentifierNode) {
                // Perl strips a trailing `::` from a bareword class name:
                //   Foo::->bar()  is equivalent to  Foo->bar()
                String className = ((IdentifierNode) object).name;
                if (className.length() > 2 && className.endsWith("::")) {
                    className = className.substring(0, className.length() - 2);
                }
                object = new StringNode(className, ((IdentifierNode) object).tokenIndex);
            }

            // A method result used as another method's invocant needs an
            // explicit Perl owner while the outer method name and arguments
            // are evaluated. The interpreter emits the matching hold/release
            // opcodes; keep the JVM path on the same lifetime boundary.
            boolean holdInvocantDuringArguments = object instanceof BinaryOperatorNode innerArrow
                    && "->".equals(innerArrow.operator)
                    && innerArrow.right instanceof BinaryOperatorNode innerCall
                    && "(".equals(innerCall.operator);
            if (holdInvocantDuringArguments) {
                BinaryOperatorNode innerArrow = (BinaryOperatorNode) object;
                innerArrow.setAnnotation("wantedObjectContext", true);
            }

            // Convert method to StringNode if needed
            if (method instanceof OperatorNode op) {
                // &method is introduced by the parser if the method is predeclared
                if (op.operator.equals("&")) {
                    method = op.operand;
                }
            }
            if (method instanceof IdentifierNode) {
                String methodName = ((IdentifierNode) method).name;
                if (methodName.startsWith("SUPER::") && method.getIndex() > 0) {
                    String lexicalPackage = emitterVisitor.ctx.symbolTable.getCurrentPackage();
                    if (lexicalPackage == null || lexicalPackage.isEmpty()) {
                        lexicalPackage = ByteCodeSourceMapper.getPackageAtLocation(
                                emitterVisitor.ctx.compilerOptions.fileName, method.getIndex());
                    }
                    methodName = lexicalPackage + "::" + methodName;
                }
                if (node.getBooleanAnnotation("indirectBlockMethod")) {
                    methodName = RuntimeCode.indirectBlockMethodName(methodName);
                }
                method = new StringNode(methodName, method.getIndex());
            }

            object.accept(scalarVisitor);
            int objectSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledObject = objectSlot >= 0;
            if (!pooledObject) {
                objectSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, objectSlot);

            int holdSlot = -1;
            boolean pooledHold = false;
            Label holdStart = null;
            int holdRangeOuter = 0;
            if (holdInvocantDuringArguments) {
                holdSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                pooledHold = holdSlot >= 0;
                if (!pooledHold) {
                    holdSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                mv.visitVarInsn(Opcodes.ALOAD, objectSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "acquireMethodInvocantHold",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)"
                                + "Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                        false);
                mv.visitVarInsn(Opcodes.ASTORE, holdSlot);
                emitterVisitor.ctx.javaClassInfo.activeMethodInvocantHoldSlots.push(holdSlot);
                holdStart = new Label();
                mv.visitLabel(holdStart);
                holdRangeOuter = emitterVisitor.ctx.javaClassInfo.enterProtectedRange();
            }

            method.accept(scalarVisitor);

            // Push __SUB__
            handleSelfCallOperator(emitterVisitor.with(RuntimeContextType.SCALAR), null);

            int subSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledSub = subSlot >= 0;
            if (!pooledSub) {
                subSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, subSlot);

            int methodSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledMethod = methodSlot >= 0;
            if (!pooledMethod) {
                methodSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, methodSlot);

            // For small literal calls, keep values in JVM locals until every
            // expression has run, then build @_ directly. Other calls retain
            // the array path so tied and aggregate argument expansion keeps
            // its existing ordering and larger calls do not consume locals.
            ListNode paramList = ListNode.makeList(arguments);
            int argCount = paramList.elements.size();
            boolean directRuntimeArray = argCount > 0 && argCount <= 5
                    && paramList.elements.stream().allMatch(argument ->
                            argument instanceof NumberNode || argument instanceof StringNode);

            int argsArraySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledArgsArray = argsArraySlot >= 0;
            if (!pooledArgsArray) {
                argsArraySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }

            EmitterVisitor listVisitor = emitterVisitor.with(RuntimeContextType.LIST);
            if (directRuntimeArray) {
                int[] argSlots = new int[argCount];
                boolean[] pooledArgSlots = new boolean[argCount];
                // Evaluate every expression before expanding array/list
                // arguments, matching the previous call-site evaluation order.
                for (int index = 0; index < argCount; index++) {
                    int argSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                    boolean pooledArg = argSlot >= 0;
                    if (!pooledArg) {
                        argSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    }
                    argSlots[index] = argSlot;
                    pooledArgSlots[index] = pooledArg;

                    paramList.elements.get(index).accept(listVisitor);
                    mv.visitVarInsn(Opcodes.ASTORE, argSlot);
                }

                // Reserve one slot for the invocant added in RuntimeCode.
                int argumentCapacity = argCount + 1;
                if (argumentCapacity <= 5) {
                    mv.visitInsn(Opcodes.ICONST_0 + argumentCapacity);
                } else {
                    mv.visitIntInsn(Opcodes.BIPUSH, argumentCapacity);
                }
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeArray", "methodCallArguments",
                        "(ILorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)"
                                + "Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;", false);
                mv.visitVarInsn(Opcodes.ASTORE, argsArraySlot);

                for (int index = 0; index < argCount; index++) {
                    mv.visitVarInsn(Opcodes.ALOAD, argSlots[index]);
                    mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                            "setArrayOfAlias",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;)Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;",
                            false);
                    mv.visitInsn(Opcodes.POP);
                }
                for (int index = argCount - 1; index >= 0; index--) {
                    if (pooledArgSlots[index]) emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
            } else {
                int stagedCapacity = argCount + 1;
                if (stagedCapacity <= 127) mv.visitIntInsn(Opcodes.BIPUSH, stagedCapacity);
                else mv.visitIntInsn(Opcodes.SIPUSH, stagedCapacity);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode", "newCallArguments",
                        "(I)Lorg/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments;", false);
                mv.visitVarInsn(Opcodes.ASTORE, argsArraySlot);

                // Argument evaluation can throw before the RuntimeCode call
                // wrapper gets a chance to finish this staging frame.
                Label argumentsStart = new Label();
                Label argumentsEnd = new Label();
                Label argumentsFailure = new Label();
                Label argumentsReady = new Label();
                mv.visitLabel(argumentsStart);
                final int argumentsRangeOuter = emitterVisitor.ctx.javaClassInfo.enterProtectedRange();
                if (argCount == 0) mv.visitInsn(Opcodes.NOP);
                for (int index = 0; index < argCount; index++) {
                    int argSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                    boolean pooledArg = argSlot >= 0;
                    if (!pooledArg) argSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    paramList.elements.get(index).accept(listVisitor);
                    mv.visitVarInsn(Opcodes.ASTORE, argSlot);
                    mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
                    mv.visitVarInsn(Opcodes.ALOAD, argSlot);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments", "add",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V", false);
                    if (pooledArg) emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
                emitterVisitor.ctx.javaClassInfo.exitProtectedRange(argumentsRangeOuter);
                mv.visitLabel(argumentsEnd);
                mv.visitJumpInsn(Opcodes.GOTO, argumentsReady);
                mv.visitLabel(argumentsFailure);
                // Keep the original throwable on the operand stack while
                // releasing only this call's acquired argument owners.
                mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
                mv.visitInsn(Opcodes.SWAP);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments", "abandon",
                        "(Ljava/lang/Throwable;)Ljava/lang/Throwable;", false);
                mv.visitInsn(Opcodes.ATHROW);
                mv.visitLabel(argumentsReady);
                // Register after the body so inner eval handlers take priority.
                mv.visitTryCatchBlock(argumentsStart, argumentsEnd, argumentsFailure, null);
            }

            // The call context is NOT stored in a local slot (see EmitSubroutine.java comment for why:
            // storing an int into a pre-null-initialised slot causes VerifyError at merge points).
            // pushCallContext() is a side-effect-free inline emission and can be called at each use point.

            // Allocate a unique callsite ID for inline method caching
            int callsiteId = nextMethodCallsiteId.getAndIncrement();
            // Perl attaches one COP per statement, so a method call at the end of a
            // multi-line chained expression reports the statement's first line, not
            // the closing `)->method` line.
            Object annotatedCallerLine = node.getAnnotation("callerLineTokenOverride");
            int statementTokenIndex = emitterVisitor.ctx.javaClassInfo.statementTokenIndex;
            int callSiteIndex = annotatedCallerLine instanceof Integer token && token > 0
                    ? token
                    : (emitterVisitor.ctx.javaClassInfo.callerLineTokenOverride > 0
                            ? emitterVisitor.ctx.javaClassInfo.callerLineTokenOverride
                            : (statementTokenIndex > 0 ? statementTokenIndex : node.left.getIndex()));
            if (callSiteIndex <= 0 && node.getIndex() > 0) {
                callSiteIndex = node.getIndex();
            }
            if (callSiteIndex > 0) {
                ByteCodeSourceMapper.setDebugInfoLineNumber(emitterVisitor.ctx, callSiteIndex);
            }

            mv.visitLdcInsn(callsiteId);
            mv.visitVarInsn(Opcodes.ALOAD, objectSlot);
            mv.visitVarInsn(Opcodes.ALOAD, methodSlot);
            mv.visitVarInsn(Opcodes.ALOAD, subSlot);
            mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
            Object autoboxBindings = node.getAnnotation("autoboxBindings");
            if (autoboxBindings instanceof java.util.Map<?, ?> bindings) {
                mv.visitLdcInsn(encodeAutoboxBindings(bindings));
            } else {
                mv.visitInsn(Opcodes.ACONST_NULL);
            }
            if (node.getBooleanAnnotation("wantedObjectContext")) {
                mv.visitLdcInsn(RuntimeContextType.OBJECT);
            } else if (node.getBooleanAnnotation("bindMethodCoderef")) {
                mv.visitLdcInsn(RuntimeContextType.METHOD_CODEREF);
            } else if (node.getBooleanAnnotation("inheritRawCallContext")) {
                mv.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "currentRawCallContext",
                        "()I",
                        false);
            } else {
                pushArrowCallContext(emitterVisitor, node);
            }
            String argsDescriptor = directRuntimeArray
                    ? "Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;"
                    : "Lorg/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments;";
            mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "callCached",
                    "(ILorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;" + argsDescriptor + "Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false); // generate a cached .call()

            if (holdInvocantDuringArguments) {
                // Keep the returned list on the operand stack while releasing
                // the temporary owner, matching RELEASE_METHOD_INVOCANT in
                // the interpreter. Exceptions from argument evaluation or
                // dispatch abandon the hold immediately and rethrow unchanged.
                emitterVisitor.ctx.javaClassInfo.exitProtectedRange(holdRangeOuter);
                Label holdEnd = new Label();
                Label holdHandler = new Label();
                Label afterHoldCleanup = new Label();
                mv.visitLabel(holdEnd);
                mv.visitVarInsn(Opcodes.ALOAD, holdSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "releaseMethodInvocantHold",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                        false);
                mv.visitJumpInsn(Opcodes.GOTO, afterHoldCleanup);
                mv.visitLabel(holdHandler);
                int holdThrowableSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                mv.visitVarInsn(Opcodes.ASTORE, holdThrowableSlot);
                mv.visitVarInsn(Opcodes.ALOAD, holdSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "releaseAbandonedMethodInvocantHold",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                        false);
                mv.visitVarInsn(Opcodes.ALOAD, holdThrowableSlot);
                mv.visitInsn(Opcodes.ATHROW);
                mv.visitLabel(afterHoldCleanup);
                // Register after argument-evaluation cleanup so that handler
                // abandons the staged arguments before this owner is retired.
                mv.visitTryCatchBlock(holdStart, holdEnd, holdHandler, null);
                int activeHoldSlot = emitterVisitor.ctx.javaClassInfo.activeMethodInvocantHoldSlots.pop();
                if (activeHoldSlot != holdSlot) {
                    throw new IllegalStateException("method invocant hold stack is unbalanced");
                }
            }

            // Tagged returns control-flow handling for method calls:
            // If RuntimeCode.callCached() returned a RuntimeControlFlowList marker (TAILCALL), handle it here.
            if (emitterVisitor.ctx.javaClassInfo.returnLabel != null
                    && emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot >= 0) {

                // Get or create a block-level dispatcher for the current loop state
                emitterVisitor.ctx.javaClassInfo.ensureGotoCollections();
                String loopStateSignature = emitterVisitor.ctx.javaClassInfo.getLoopStateSignature();
                Label blockDispatcher = emitterVisitor.ctx.javaClassInfo.blockDispatcherLabels.get(emitterVisitor.ctx.javaClassInfo.blockDispatcherKey(loopStateSignature));
                boolean isFirstUse = (blockDispatcher == null);

                if (isFirstUse) {
                    blockDispatcher = new Label();
                    emitterVisitor.ctx.javaClassInfo.blockDispatcherLabels.put(emitterVisitor.ctx.javaClassInfo.blockDispatcherKey(loopStateSignature), blockDispatcher);
                }

                Label notControlFlow = new Label();

                // Store result in temp slot
                mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);

                // Keep the JVM path on the same ownership-aware tail-call
                // handoff as the bytecode interpreter. In particular this
                // drains only deferred owners from the abandoned @_ frame.
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
                pushArrowCallContext(emitterVisitor, node);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "resolveTailCalls",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                        false);
                mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);

                // Load and check if it's a control flow marker
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "isNonLocalGoto",
                        "()Z",
                        false);
                mv.visitJumpInsn(Opcodes.IFEQ, notControlFlow);

                // Marked: check if TAILCALL (handle locally with trampoline)
                Label tailcallLoop = new Label();
                Label notTailcall = new Label();

                // Check if type is TAILCALL
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
                mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                        "getControlFlowType",
                        "()Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;",
                        false);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/ControlFlowType",
                        "ordinal",
                        "()I",
                        false);
                mv.visitInsn(Opcodes.ICONST_4);  // TAILCALL.ordinal() = 4
                mv.visitJumpInsn(Opcodes.IF_ICMPNE, notTailcall);

                // TAILCALL trampoline loop - handle tail calls at the call site
                mv.visitLabel(tailcallLoop);

                // Extract codeRef and args from the marker
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
                mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                        "getTailCallCodeRef",
                        "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
                mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.tailCallCodeRefSlot);

                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                        "getTailCallArgs",
                        "()Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;",
                        false);
                mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.tailCallArgsSlot);

                // Call target: RuntimeCode.apply(codeRef, "tailcall", args, context)
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.tailCallCodeRefSlot);
                mv.visitLdcInsn("tailcall");
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.tailCallArgsSlot);
                if (node.getBooleanAnnotation("wantedObjectContext")) {
                    mv.visitLdcInsn(RuntimeContextType.OBJECT);
                } else if (node.getBooleanAnnotation("inheritRawCallContext")) {
                    mv.visitMethodInsn(
                            Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "currentRawCallContext",
                            "()I",
                            false);
                } else {
                    pushArrowCallContext(emitterVisitor, node);
                }
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "apply",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                        false);

                // Store result to controlFlowTempSlot
                mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);

                // Check if result is still a control flow marker
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "isNonLocalGoto",
                        "()Z",
                        false);
                mv.visitJumpInsn(Opcodes.IFEQ, notControlFlow);  // Not marked, done

                // Marked: check if still TAILCALL
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
                mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                        "getControlFlowType",
                        "()Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;",
                        false);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/ControlFlowType",
                        "ordinal",
                        "()I",
                        false);
                mv.visitInsn(Opcodes.ICONST_4);  // TAILCALL.ordinal() = 4
                mv.visitJumpInsn(Opcodes.IF_ICMPEQ, tailcallLoop);  // Still TAILCALL, loop

                // Not TAILCALL - different marker (LAST/NEXT/REDO/GOTO), dispatch it
                mv.visitJumpInsn(Opcodes.GOTO, blockDispatcher);

                // Not TAILCALL initially - jump to block dispatcher
                mv.visitLabel(notTailcall);
                mv.visitJumpInsn(Opcodes.GOTO, blockDispatcher);

                // Not a control flow marker - load it back and continue
                mv.visitLabel(notControlFlow);
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);

                // If this is the first use of this dispatcher, emit it now
                if (isFirstUse) {
                    Label skipDispatcher = new Label();
                    mv.visitJumpInsn(Opcodes.GOTO, skipDispatcher);
                    EmitSubroutine.emitBlockDispatcher(mv, emitterVisitor, blockDispatcher, new JavaClassInfo.SpillRef[0]);
                    mv.visitLabel(skipDispatcher);
                }
            }

            if (pooledArgsArray) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
            if (pooledSub) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
            if (pooledMethod) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
            if (pooledHold) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
            if (pooledObject) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR
                    || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE) {
                // Method dispatch produces a RuntimeList. Once the caller has
                // selected scalar/lvalue context, recycle only a private
                // one-scalar result wrapper; normal lists and markers are
                // unchanged.
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD,
                        emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList", "scalarAndRecycle",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                // Remove the value from the stack
                emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
            }
        }
    }

    private static String encodeAutoboxBindings(java.util.Map<?, ?> bindings) {
        StringBuilder encoded = new StringBuilder();
        for (var entry : bindings.entrySet()) {
            if (!encoded.isEmpty()) encoded.append(';');
            encoded.append(entry.getKey()).append('=');
            if (entry.getValue() instanceof java.util.List<?> classes) {
                for (int i = 0; i < classes.size(); i++) {
                    if (i > 0) encoded.append('|');
                    encoded.append(classes.get(i));
                }
            }
        }
        return encoded.toString();
    }


    public static void handleArrowArrayDeref(EmitterVisitor emitterVisitor, BinaryOperatorNode node, String arrayOperation) {
        if ("get".equals(arrayOperation)
                && (emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE
                    || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE_LIST
                    || node.getBooleanAnnotation("autovivificationStoreTarget"))) {
            arrayOperation = "getForStore";
            markStoreTargetDereferences(node.left);
        }
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) ->[] ");
        MethodVisitor mv = emitterVisitor.ctx.mv;
        EmitterVisitor scalarVisitor =
                emitterVisitor.with(RuntimeContextType.SCALAR); // execute operands in scalar context

        node.left.accept(scalarVisitor);

        int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledLeft = leftSlot >= 0;
        if (!pooledLeft) {
            leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }
        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

        ArrayLiteralNode right = (ArrayLiteralNode) node.right;
        boolean isSingleRange = right.elements.size() == 1 &&
                right.elements.getFirst() instanceof BinaryOperatorNode binOp &&
                "..".equals(binOp.operator);

        if (right.elements.size() == 1 && !isSingleRange) {
            // Single index: use get/delete/exists methods
            Node elem = right.elements.getFirst();
            Integer cachedArrayFieldSlot = null;
            var readOnlyCandidate = emitterVisitor.ctx.javaClassInfo.readOnlyArgumentCandidate;
            if ("get".equals(arrayOperation)
                    && readOnlyCandidate != null
                    && readOnlyCandidate.freshScalarReturn()
                    && readOnlyCandidate.stableArrayFieldCells()
                    && emitterVisitor.ctx.javaClassInfo.readOnlyArgumentFlagSlot >= 0
                    && !emitterVisitor.ctx.javaClassInfo.emittingReadOnlyArgumentFallback
                    && elem instanceof NumberNode number
                    && number.value.matches("[0-9]+")
                    && node.left instanceof OperatorNode scalar
                    && "$".equals(scalar.operator)
                    && scalar.operand instanceof IdentifierNode identifier) {
                try {
                    int index = Integer.parseInt(number.value);
                    Integer argumentIndex = readOnlyCandidate.argumentIndices()
                            .get("$" + identifier.name);
                    if (argumentIndex != null
                            && argumentIndex == readOnlyCandidate.hashArgumentIndex()
                            && readOnlyCandidate.arrayIndices().contains(index)) {
                        cachedArrayFieldSlot = emitterVisitor.ctx.javaClassInfo
                                .readOnlyArgumentArrayFieldSlots.get(index);
                    }
                } catch (NumberFormatException ignored) {
                    // Large array indices use the normal dereference path.
                }
            }
            if (arrayOperation.equals("get")
                    && elem instanceof BinaryOperatorNode adjustedIndex
                    && (adjustedIndex.operator.equals("+") || adjustedIndex.operator.equals("-"))
                    && adjustedIndex.right instanceof NumberNode literal
                    && adjustedIndex.left != null) {
                Integer adjustment = parseIntegerIndexAdjustment(literal.value);
                if (adjustment != null) {
                    adjustedIndex.left.accept(scalarVisitor);
                    int indexBaseSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                    boolean pooledIndexBase = indexBaseSlot >= 0;
                    if (!pooledIndexBase) {
                        indexBaseSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    }
                    mv.visitVarInsn(Opcodes.ASTORE, indexBaseSlot);
                    mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
                    mv.visitVarInsn(Opcodes.ALOAD, indexBaseSlot);
                    mv.visitLdcInsn(adjustment);
                    mv.visitInsn(adjustedIndex.operator.equals("-")
                            ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    mv.visitInsn(emitterVisitor.ctx.symbolTable.isWarningCategoryEnabled("uninitialized")
                            ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    Object useIntegerAnnotation = adjustedIndex.getAnnotation("useInteger");
                    boolean integerMode = useIntegerAnnotation instanceof Boolean value
                            ? value
                            : emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER);
                    mv.visitInsn(integerMode ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    boolean strictRefs = emitterVisitor.ctx.symbolTable
                            .isStrictOptionEnabled(Strict.HINT_STRICT_REFS);
                    if (strictRefs) {
                        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                "arrayDerefGetAdjusted",
                                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;IZZZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    } else {
                        emitterVisitor.pushCurrentPackage();
                        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                "arrayDerefGetAdjustedNonStrict",
                                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;IZZZLjava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    }
                    if (pooledIndexBase) {
                        emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                    }
                    if (pooledLeft) {
                        emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                    }
                    EmitOperator.handleVoidContextForTied(emitterVisitor);
                    return;
                }
            }
            elem.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

            int indexSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledIndex = indexSlot >= 0;
            if (!pooledIndex) {
                indexSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, indexSlot);

            Label ordinaryArrayDereference = null;
            Label arrayDereferenceDone = null;
            if (cachedArrayFieldSlot != null) {
                ordinaryArrayDereference = new Label();
                arrayDereferenceDone = new Label();
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ILOAD,
                        emitterVisitor.ctx.javaClassInfo.readOnlyArgumentFlagSlot);
                emitterVisitor.ctx.mv.visitJumpInsn(Opcodes.IFEQ, ordinaryArrayDereference);
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, cachedArrayFieldSlot);
                emitterVisitor.ctx.mv.visitJumpInsn(Opcodes.GOTO, arrayDereferenceDone);
                emitterVisitor.ctx.mv.visitLabel(ordinaryArrayDereference);
            }

            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, indexSlot);

            // Check if strict refs is enabled at compile time
            if (emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_STRICT_REFS)) {
                // Use strict version (throws error on symbolic references)
                String methodName = switch (arrayOperation) {
                    case "get" -> "arrayDerefGet";
                    case "getForStore" -> "arrayDerefGetForStore";
                    case "delete" -> "arrayDerefDelete";
                    case "deleteLocal" -> "arrayDerefDeleteLocal";
                    case "exists" -> "arrayDerefExists";
                    default ->
                            throw new PerlCompilerException(node.tokenIndex, "Not implemented: array operation: " + arrayOperation, emitterVisitor.ctx.errorUtil);
                };
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        methodName, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            } else {
                // Use non-strict version (allows symbolic references)
                String methodName = switch (arrayOperation) {
                    case "get" -> "arrayDerefGetNonStrict";
                    case "getForStore" -> "arrayDerefGetForStoreNonStrict";
                    case "delete" -> "arrayDerefDeleteNonStrict";
                    case "deleteLocal" -> "arrayDerefDeleteLocalNonStrict";
                    case "exists" -> "arrayDerefExistsNonStrict";
                    default ->
                            throw new PerlCompilerException(node.tokenIndex, "Not implemented: array operation: " + arrayOperation, emitterVisitor.ctx.errorUtil);
                };
                // Push the current package name for symbolic reference resolution
                emitterVisitor.pushCurrentPackage();
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        methodName, "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            }

            if (cachedArrayFieldSlot != null) {
                emitterVisitor.ctx.mv.visitLabel(arrayDereferenceDone);
            }

            if (pooledIndex) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }

            if (pooledLeft) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }

            // Only force FETCH for "get" operations - delete/exists can return null
            if (arrayOperation.equals("get")) {
                EmitOperator.handleVoidContextForTied(emitterVisitor);
            } else {
                EmitOperator.handleVoidContext(emitterVisitor);
            }
            return;
        } else {
            // Multiple indices: use slice method (only for get operation)
            if (!arrayOperation.equals("get")) {
                throw new PerlCompilerException(node.tokenIndex, "Array slice not supported for " + arrayOperation, emitterVisitor.ctx.errorUtil);
            }

            // Emit the indices as a RuntimeList
            ListNode nodeRight = right.asListNode();
            nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));

            int indexListSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledIndexList = indexListSlot >= 0;
            if (!pooledIndexList) {
                indexListSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, indexListSlot);

            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, indexListSlot);

            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "arrayDerefGetSlice", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);

            if (pooledIndexList) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }

            // Context conversion: list slice in scalar/void contexts
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                // Convert RuntimeList to RuntimeScalar (Perl scalar slice semantics)
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
            }

            if (pooledLeft) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        }
        // No handleVoidContextForTied here - slices already handle void context with POP above
    }

    private static Integer parseIntegerIndexAdjustment(String literal) {
        try {
            return Integer.valueOf(literal.replace("_", ""));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static void handleArrowHashDeref(EmitterVisitor emitterVisitor, BinaryOperatorNode node, String hashOperation) {
        if ("get".equals(hashOperation)
                && Boolean.TRUE.equals(node.getAnnotation("existsChain"))) {
            hashOperation = "getForExists";
        } else if ("get".equals(hashOperation)
                && Boolean.TRUE.equals(node.getAnnotation("deleteChain"))) {
            hashOperation = "getForDelete";
        } else if ("get".equals(hashOperation)
                && Boolean.TRUE.equals(node.getAnnotation("foreachSource"))) {
            hashOperation = "getForForeach";
        } else if ("get".equals(hashOperation)
                && node.getBooleanAnnotation("autovivificationStoreIntermediate")) {
            hashOperation = "getForStoreIntermediate";
        } else if ("get".equals(hashOperation)
                && node.getBooleanAnnotation("autovivificationStoreTarget")) {
            hashOperation = "getForStore";
        } else if ("get".equals(hashOperation)
                && (emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE
                    || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE_LIST
                    || node.getBooleanAnnotation("autovivificationStoreTarget"))) {
            hashOperation = "getForStore";
            markStoreTargetDereferences(node.left);
        }
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(BinaryOperatorNode) ->{} " + node);
        if (node.left instanceof OperatorNode sigil && "%".equals(sigil.operator)) {
            throw new PerlCompilerException(
                    node.tokenIndex, "Can't use a hash as a reference", emitterVisitor.ctx.errorUtil);
        }
        EmitterVisitor scalarVisitor =
                emitterVisitor.with(RuntimeContextType.SCALAR); // execute operands in scalar context

        node.left.accept(scalarVisitor);

        int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledLeft = leftSlot >= 0;
        if (!pooledLeft) {
            leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }
        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

        // emit the {0} as a RuntimeList
        ListNode nodeRight = ((HashLiteralNode) node.right).asListNode();

        if (!nodeRight.elements.isEmpty()) {
            Node nodeZero = nodeRight.elements.getFirst();
            if (nodeRight.elements.size() == 1 && nodeZero instanceof IdentifierNode) {
                // Convert IdentifierNode to StringNode:  {a} to {"a"}
                nodeRight.elements.set(0, new StringNode(((IdentifierNode) nodeZero).name, ((IdentifierNode) nodeZero).tokenIndex));
            }
        }

        boolean verifiedPlainHashArgument = false;
        String verifiedPlainHashAsciiKey = null;
        Integer cachedHashFieldSlot = null;
        var readOnlyCandidate = emitterVisitor.ctx.javaClassInfo.readOnlyArgumentCandidate;
        if ("get".equals(hashOperation)
                && readOnlyCandidate != null
                && readOnlyCandidate.freshScalarReturn()
                && emitterVisitor.ctx.javaClassInfo.readOnlyArgumentFlagSlot >= 0
                && !emitterVisitor.ctx.javaClassInfo.emittingReadOnlyArgumentFallback
                && nodeRight.elements.size() == 1
                && nodeRight.elements.getFirst() instanceof StringNode key
                && node.left instanceof OperatorNode scalar
                && "$".equals(scalar.operator)
                && scalar.operand instanceof IdentifierNode identifier) {
            Integer argumentIndex = readOnlyCandidate.argumentIndices().get("$" + identifier.name);
            verifiedPlainHashArgument = argumentIndex != null
                    && argumentIndex == readOnlyCandidate.hashArgumentIndex()
                    && readOnlyCandidate.hashKeys().contains(key.value);
            if (verifiedPlainHashArgument && key.value.chars().allMatch(character -> character < 128)) {
                verifiedPlainHashAsciiKey = key.value;
            }
            if (verifiedPlainHashArgument && readOnlyCandidate.stableHashFieldCells()) {
                cachedHashFieldSlot = emitterVisitor.ctx.javaClassInfo
                        .readOnlyArgumentHashFieldSlots.get(key.value);
            }
        }

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit -> (HashLiteralNode) autoquote " + node.right);
        if (nodeRight.elements.size() > 1) {
            // Multiple elements: join them with $; (SUBSEP), like $h{a,b,c}
            emitterVisitor.ctx.mv.visitLdcInsn("main::;");
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "getGlobalVariable", "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            nodeRight.accept(emitterVisitor.with(RuntimeContextType.LIST));
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/operators/StringOperators",
                    "join", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        } else {
            nodeRight.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        }

        int keySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledKey = keySlot >= 0;
        if (!pooledKey) {
            keySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }
        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, keySlot);

        Label ordinaryHashDereference = null;
        Label hashDereferenceDone = null;
        boolean strictRefs = emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(
                Strict.HINT_STRICT_REFS);
        if (verifiedPlainHashArgument) {
            ordinaryHashDereference = new Label();
            hashDereferenceDone = new Label();
            emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ILOAD,
                    emitterVisitor.ctx.javaClassInfo.readOnlyArgumentFlagSlot);
            emitterVisitor.ctx.mv.visitJumpInsn(Opcodes.IFEQ, ordinaryHashDereference);
            if (cachedHashFieldSlot != null) {
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, cachedHashFieldSlot);
            } else {
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
                emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, keySlot);
                boolean asciiLiteralKey = verifiedPlainHashAsciiKey != null;
                if (asciiLiteralKey) emitterVisitor.ctx.mv.visitLdcInsn(verifiedPlainHashAsciiKey);
                if (strictRefs) {
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            asciiLiteralKey
                                    ? "hashDerefGetForVerifiedPlainHashMethodAsciiKey"
                                    : "hashDerefGetForVerifiedPlainHashMethod",
                            asciiLiteralKey
                                    ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                    : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                } else {
                    emitterVisitor.pushCurrentPackage();
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            asciiLiteralKey
                                    ? "hashDerefGetForVerifiedPlainHashMethodAsciiKeyNonStrict"
                                    : "hashDerefGetForVerifiedPlainHashMethodNonStrict",
                            asciiLiteralKey
                                    ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                                    : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                }
            }
            emitterVisitor.ctx.mv.visitJumpInsn(Opcodes.GOTO, hashDereferenceDone);
            emitterVisitor.ctx.mv.visitLabel(ordinaryHashDereference);
        }

        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, keySlot);

        // Check if strict refs is enabled at compile time
        if (strictRefs) {
            // Use strict version (throws error on symbolic references)
            String methodName = switch (hashOperation) {
                case "get" -> "hashDerefGet";
                case "getForStore" -> "hashDerefGetForStore";
                case "getForStoreIntermediate" -> "hashDerefGetForStoreIntermediate";
                case "getForForeach" -> "hashDerefGetForForeach";
                case "getForExists" -> "hashDerefGetForExists";
                case "getForDelete" -> "hashDerefGetForDelete";
                case "getForLocal" -> "hashDerefGetForLocal";
                case "delete" -> "hashDerefDeleteInContext";
                case "deleteLocal" -> "hashDerefDeleteLocal";
                case "exists" -> "hashDerefExists";
                default ->
                        throw new PerlCompilerException(node.tokenIndex, "Not implemented: hash operation: " + hashOperation, emitterVisitor.ctx.errorUtil);
            };
            if (hashOperation.equals("delete")) {
                emitterVisitor.pushCallContext();
            }
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    methodName, hashOperation.equals("delete")
                            ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                            : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        } else {
            // Use non-strict version (allows symbolic references)
            String methodName = switch (hashOperation) {
                case "get" -> "hashDerefGetNonStrict";
                case "getForStore" -> "hashDerefGetForStoreNonStrict";
                case "getForStoreIntermediate" -> "hashDerefGetForStoreIntermediateNonStrict";
                case "getForForeach" -> "hashDerefGetForForeachNonStrict";
                case "getForExists" -> "hashDerefGetForExistsNonStrict";
                case "getForDelete" -> "hashDerefGetForDeleteNonStrict";
                case "getForLocal" -> "hashDerefGetForLocalNonStrict";
                case "delete" -> "hashDerefDeleteInContextNonStrict";
                case "deleteLocal" -> "hashDerefDeleteLocalNonStrict";
                case "exists" -> "hashDerefExistsNonStrict";
                default ->
                        throw new PerlCompilerException(node.tokenIndex, "Not implemented: hash operation: " + hashOperation, emitterVisitor.ctx.errorUtil);
            };
            // Push the current package name for symbolic reference resolution
            emitterVisitor.pushCurrentPackage();
            if (hashOperation.equals("delete")) {
                emitterVisitor.pushCallContext();
            }
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    methodName, hashOperation.equals("delete")
                            ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                            : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        }
        if (hashDereferenceDone != null) {
            emitterVisitor.ctx.mv.visitLabel(hashDereferenceDone);
        }

        if (pooledKey) {
            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
        }

        if (pooledLeft) {
            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
        }

        // Only force FETCH for "get" operations - delete/exists can return null
        if (hashOperation.equals("get") || hashOperation.equals("getForLocal")
                || hashOperation.equals("getForStore")) {
            EmitOperator.handleVoidContextForTied(emitterVisitor);
        } else {
            EmitOperator.handleVoidContext(emitterVisitor);
        }
    }

    private static void emitKeyValueHashSliceScalarWarning(
            EmitterVisitor emitterVisitor, BinaryOperatorNode node, OperatorNode sigilNode) {
        if (emitterVisitor.ctx.contextType != RuntimeContextType.SCALAR
                || !(sigilNode.operand instanceof IdentifierNode identifier)) {
            return;
        }
        String keys = "...";
        if (node.right instanceof HashLiteralNode keyNode
                && keyNode.elements.size() == 1
                && keyNode.elements.getFirst() instanceof StringNode key) {
            keys = "\"" + key.value + "\"";
        }
        String hashName = identifier.name;
        String message = "%" + hashName + "{" + keys
                + "} in scalar context better written as $" + hashName + "{" + keys + "}";
        MethodVisitor mv = emitterVisitor.ctx.mv;
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(message);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>",
                "(Ljava/lang/String;)V", false);
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(emitterVisitor.ctx.errorUtil.warningLocation(node.tokenIndex));
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>",
                "(Ljava/lang/String;)V", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/operators/WarnDie", "warn",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitKeyValueArraySliceScalarWarning(
            EmitterVisitor emitterVisitor, BinaryOperatorNode node, OperatorNode sigilNode) {
        if (emitterVisitor.ctx.contextType != RuntimeContextType.SCALAR
                || !(sigilNode.operand instanceof IdentifierNode identifier)) {
            return;
        }
        String indices = "...";
        if (node.right instanceof ArrayLiteralNode indexNode
                && indexNode.elements.size() == 1 && indexNode.elements.getFirst() instanceof NumberNode index) {
            indices = index.value;
        }
        String arrayName = identifier.name;
        String message = "%" + arrayName + "[" + indices
                + "] in scalar context better written as $" + arrayName + "[" + indices + "]";
        MethodVisitor mv = emitterVisitor.ctx.mv;
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(message);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>",
                "(Ljava/lang/String;)V", false);
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(emitterVisitor.ctx.errorUtil.warningLocation(node.tokenIndex));
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>",
                "(Ljava/lang/String;)V", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/operators/WarnDie", "warn",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                false);
        mv.visitInsn(Opcodes.POP);
    }
}
