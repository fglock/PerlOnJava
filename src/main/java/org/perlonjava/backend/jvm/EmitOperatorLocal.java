package org.perlonjava.backend.jvm;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.LValueVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

public class EmitOperatorLocal {
    private static void markLocalArrayDereferenceInputs(Node node, boolean root) {
        if (node instanceof BinaryOperatorNode binary && binary.operator.equals("[")) {
            if (!root) {
                binary.setAnnotation("localIntermediateArrayAccess", true);
            }
            markLocalArrayDereferenceInputs(binary.left, false);
        } else if (node instanceof OperatorNode operator && operator.operator.equals("$")) {
            // The scalar sigil wraps the complete local target; it does not
            // introduce an intermediate dereference level.
            markLocalArrayDereferenceInputs(operator.operand, root);
        }
    }

    // Handles the 'local' operator.
    static void handleLocal(EmitterVisitor emitterVisitor, OperatorNode node) {
        handleLocal(emitterVisitor, node, -1);
    }

    static void handleLocal(EmitterVisitor emitterVisitor, OperatorNode node, int initializerSlot) {
        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Mark that this subroutine uses local variables.
        // This is used by return to clone values before local teardown.
        emitterVisitor.ctx.javaClassInfo.usesLocal = true;

        // Check if this is a declared reference (local \$x)
        boolean isDeclaredReference = node.annotations != null &&
                Boolean.TRUE.equals(node.annotations.get("isDeclaredReference"));

        // Perl accepts the legacy spelling `local undef $/`, but parses it as
        // local(undef($/)): the target is simply undefined and is not restored
        // when the scope exits.  There is no lvalue for local() itself to save.
        // Falling through to the generic localization path used to consume the
        // undef result in VOID context and then invoke pushLocalVariable() with
        // an empty operand stack, producing invalid JVM bytecode.
        if (node.operand instanceof OperatorNode opNode && opNode.operator.equals("undef")) {
            node.operand.accept(emitterVisitor);
            return;
        }

        Node localOperand = node.operand;
        if (isKeyValueSlice(localOperand)) {
            throw new PerlCompilerException(node.tokenIndex,
                    "Can't modify " + keyValueSliceDescription(localOperand) + " in local", emitterVisitor.ctx.errorUtil);
        }
        if (localOperand instanceof OperatorNode sigilNode
                && (sigilNode.operator.equals("@") || sigilNode.operator.equals("%"))) {
            Node dereferenceOperand = sigilNode.operand;
            if (dereferenceOperand instanceof BlockNode block && block.elements.size() == 1) {
                dereferenceOperand = block.elements.getFirst();
            }
            if (dereferenceOperand instanceof OperatorNode dereference
                    && dereference.operator.equals("\\")) {
                // This error is runtime-visible: `eval { local %{$ref} }`
                // must catch it rather than abort compilation of the outer
                // program.  Match the interpreter's REJECT_LOCALIZE_REFERENCE
                // opcode by evaluating the reference and rejecting it here.
                var location = emitterVisitor.ctx.errorUtil
                        .getSourceLocationAccurate(node.tokenIndex);
                mv.visitLdcInsn("Can't localize through a reference at "
                        + location.fileName() + " line " + location.lineNumber() + ".\n");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "rejectLocalizeThroughReference",
                        "(Ljava/lang/String;)V",
                        false);
                // The helper always throws, but retain a formal scalar result
                // on the unreachable normal-flow path for ASM frame merging.
                mv.visitFieldInsn(Opcodes.GETSTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                        "scalarUndef",
                        "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");
                EmitOperator.handleVoidContext(emitterVisitor);
                return;
            }
        }

        if (node.operand instanceof OperatorNode opNode && opNode.operator.equals("$")) {
            // Check if the variable is global or 'our' variable
            if (opNode.operand instanceof IdentifierNode idNode) {
                String varName = opNode.operator + idNode.name;
                int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
                // Use GlobalRuntimeScalar.makeLocal() for:
                // 1. Truly global variables (not in symbol table)
                // 2. 'our' variables (even if in symbol table, they're global package variables)
                // This ensures 'local $OurVar' works correctly inside subroutines
                boolean isOurVariable = false;
                if (varIndex != -1) {
                    var symbolEntry = emitterVisitor.ctx.symbolTable.getSymbolEntry(varName);
                    isOurVariable = symbolEntry != null && "our".equals(symbolEntry.decl());
                }
                // A symbol-table entry for a non-our scalar is a lexical.
                // It must be rejected here, before the generic lvalue path,
                // rather than localized as its runtime scalar object.
                if (varIndex != -1 && !isOurVariable) {
                    throw new PerlCompilerException(node.tokenIndex,
                            "Can't localize lexical variable " + varName,
                            emitterVisitor.ctx.errorUtil);
                }
                if (varIndex == -1 || isOurVariable) {
                    // Variable is global or 'our' - use makeLocal
                    String fullName = NameNormalizer.normalizeVariableName(idNode.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
                    mv.visitLdcInsn(fullName);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalRuntimeScalar",
                            fullName.endsWith("::_") ? "makeLocalForForeach" : "makeLocal",
                            "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);

                    // If this is a declared reference and not void context, create and return a reference
                    if (isDeclaredReference && emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                                "createReference",
                                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    }
                    EmitOperator.handleVoidContext(emitterVisitor);
                    return;
                }
            }
        }

        // Handle local @array for global/our arrays.
        // Uses GlobalRuntimeArray.makeLocal() to save/restore the globalArrays map entry,
        // not just the array contents. This ensures references taken to a localized array
        // (e.g., \@ARGV inside local @ARGV) retain their values after scope exit.
        if (node.operand instanceof OperatorNode opNode && opNode.operator.equals("@")) {
            if (opNode.operand instanceof IdentifierNode idNode) {
                String varName = opNode.operator + idNode.name;
                int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
                boolean isOurVariable = false;
                if (varIndex != -1) {
                    var symbolEntry = emitterVisitor.ctx.symbolTable.getSymbolEntry(varName);
                    isOurVariable = symbolEntry != null && "our".equals(symbolEntry.decl());
                }
                // @_ is always lexical (parameter at slot 1) - use register-based
                // localization, not global. This matches EmitVariable.java line 410
                // where @_ access is always treated as lexical.
                boolean isAtUnderscore = varName.equals("@_");
                if ((varIndex == -1 || isOurVariable) && !isAtUnderscore) {
                    String fullName = NameNormalizer.normalizeVariableName(idNode.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
                    mv.visitLdcInsn(fullName);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalRuntimeArray",
                            "makeLocal",
                            "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;",
                            false);
                    if (isDeclaredReference && emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                                "createReference",
                                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    }
                    EmitOperator.handleVoidContext(emitterVisitor);
                    return;
                }
            }
        }

        // Handle local %hash for global/our hashes.
        // Uses GlobalRuntimeHash.makeLocal() to save/restore the globalHashes map entry,
        // not just the hash contents. This is needed because `*glob = \%hash` replaces
        // the map entry, and a simple save/restore of contents would lose the reference.
        if (node.operand instanceof OperatorNode opNode && opNode.operator.equals("%")) {
            if (opNode.operand instanceof IdentifierNode idNode) {
                String varName = opNode.operator + idNode.name;
                int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
                boolean isOurVariable = false;
                if (varIndex != -1) {
                    var symbolEntry = emitterVisitor.ctx.symbolTable.getSymbolEntry(varName);
                    isOurVariable = symbolEntry != null && "our".equals(symbolEntry.decl());
                }
                if (varIndex == -1 || isOurVariable) {
                    String fullName = NameNormalizer.normalizeVariableName(idNode.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
                    mv.visitLdcInsn(fullName);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalRuntimeHash",
                            "makeLocal",
                            "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;",
                            false);
                    if (isDeclaredReference && emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                                "createReference",
                                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    }
                    EmitOperator.handleVoidContext(emitterVisitor);
                    return;
                }
            }
        }

        // Array-element localization must replace the container slot. In
        // particular, $_[n] may alias a read-only literal supplied by the
        // caller, and saving/mutating that scalar object raises instead of
        // providing Perl's writable localized value.
        if (node.operand instanceof BinaryOperatorNode binNode
                && binNode.operator.equals("[")
                && binNode.left instanceof OperatorNode sigNode
                && sigNode.operator.equals("$")
                && sigNode.operand instanceof IdentifierNode) {
            Dereference.handleArrayElementOperator(
                    emitterVisitor.with(LValueVisitor.getContext(node.operand)),
                    binNode,
                    "localize");
            return;
        }

        // emit the lvalue
        boolean hashSliceTarget = node.operand instanceof BinaryOperatorNode slice
                && slice.operator.equals("{")
                && slice.left instanceof OperatorNode sigil
                && sigil.operator.equals("@");
        int lvalueContext = hashSliceTarget
                ? RuntimeContextType.LIST : LValueVisitor.getContext(node.operand);

        if (node.operand instanceof ListNode listNode) {
            for (Node child : listNode.elements) {
                // Skip undef in local lists - it's a no-op
                if (child instanceof OperatorNode opNode && opNode.operator.equals("undef")) {
                    continue;
                }
                // For declared references like local (\$f, $g), extract the variable from \$f
                Node varToLocalize = child;
                if (child instanceof OperatorNode opNode && opNode.operator.equals("\\")) {
                    // This is \$var - extract the inner variable
                    varToLocalize = opNode.operand;
                }
                // A hash/array element in a local(...) list is still a scalar
                // lvalue.  Emitting it as VOID makes LValueVisitor infer the
                // surrounding list context and can select the list proxy path,
                // which does not save a bare tied element correctly.
                boolean hashSlice = varToLocalize instanceof BinaryOperatorNode hashSliceNode
                        && hashSliceNode.operator.equals("{")
                        && hashSliceNode.left instanceof OperatorNode sliceSigil
                        && sliceSigil.operator.equals("@");
                int childContext = hashSlice
                        ? RuntimeContextType.LIST
                        : varToLocalize instanceof BinaryOperatorNode
                                ? RuntimeContextType.SCALAR
                                : RuntimeContextType.VOID;
                handleLocal(emitterVisitor.with(childContext),
                        new OperatorNode("local", varToLocalize, node.tokenIndex));
                if (childContext != RuntimeContextType.VOID) {
                    // The element's own value is not part of this list's result;
                    // leaving it would make the operand stack depth differ between
                    // paths that merge later (for example at an eval handler).
                    mv.visitInsn(Opcodes.POP);
                }
            }

            // Return the list with references if isDeclaredReference is set
            if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                if (isDeclaredReference) {
                    // For declared references, return a list of references to the variables
                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);

                    for (Node child : listNode.elements) {
                        // Handle both direct variables ($f) and declared refs (\$f)
                        Node varNode = child;
                        if (child instanceof OperatorNode elemOpNode) {
                            if (elemOpNode.operator.equals("\\") && elemOpNode.operand instanceof OperatorNode innerOp) {
                                // This is \$var - use the inner variable
                                varNode = innerOp;
                            }
                        }

                        if (varNode instanceof OperatorNode varOpNode && "$@%".contains(varOpNode.operator)) {
                            mv.visitInsn(Opcodes.DUP);
                            varNode.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                    "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                                    "createReference",
                                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                    false);
                            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                                    "add",
                                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                                    false);
                        }
                    }
                    // List is on stack, don't call handleVoidContext
                } else {
                    node.operand.accept(emitterVisitor.with(lvalueContext));
                    EmitOperator.handleVoidContext(emitterVisitor);
                }
            }
            // In VOID context, nothing to return
            return;
        }

        // For declared references like local \%h, extract the actual variable
        Node varToLocal = node.operand;
        if (node.operand instanceof OperatorNode opNode && opNode.operator.equals("\\")) {
            varToLocal = opNode.operand;
            lvalueContext = LValueVisitor.getContext(varToLocal);
        }

        boolean isTypeglob = varToLocal instanceof OperatorNode operatorNode && operatorNode.operator.equals("*");
        
        // For local *GLOB, get the actual global glob from globalIORefs (not a detached copy).
        // pushLocalVariable(RuntimeGlob) will save state, create a new glob in globalIORefs,
        // and return the NEW glob. This ensures \do { local *FH } captures a unique glob.
        if (isTypeglob && varToLocal instanceof OperatorNode opNode2 && opNode2.operand instanceof IdentifierNode idNode) {
            String fullName = NameNormalizer.normalizeVariableName(idNode.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
            mv.visitLdcInsn(fullName);
            mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "getGlobalIO",
                    "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeGlob;",
                    false);
        } else {
            emitLocalDereferenceCheck(emitterVisitor, varToLocal);
            markLocalArrayDereferenceInputs(varToLocal, true);
            // For direct hash element access (local $hash{key}), use getForLocal instead of get.
            // This ensures the proxy holds parent+key refs so restore survives hash reassignment.
            if (varToLocal instanceof BinaryOperatorNode binNode && binNode.operator.equals("{")
                    && binNode.left instanceof OperatorNode sigNode
                    && (sigNode.operator.equals("$") || sigNode.operator.equals("%"))
                    && sigNode.operand instanceof IdentifierNode) {
                Dereference.handleHashElementOperator(emitterVisitor.with(lvalueContext), binNode, "getForLocal");
            } else if (varToLocal instanceof BinaryOperatorNode binNode && binNode.operator.equals("{")
                    && binNode.left instanceof OperatorNode sigNode && sigNode.operator.equals("@")) {
                Dereference.handleHashElementOperator(emitterVisitor.with(lvalueContext), binNode, "getForLocal");
            } else if (varToLocal instanceof BinaryOperatorNode binNode && binNode.operator.equals("->")
                    && binNode.right instanceof HashLiteralNode) {
                // For arrow hash dereference (local $ref->{key}), use getForLocal via arrow deref path.
                Dereference.handleArrowHashDeref(emitterVisitor.with(lvalueContext), binNode, "getForLocal");
            } else {
                varToLocal.accept(emitterVisitor.with(lvalueContext));
            }
        }
        
        // save the old value
        if (isTypeglob) {
            if (initializerSlot >= 0) mv.visitVarInsn(Opcodes.ALOAD, initializerSlot);
            else mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "pushLocalGlob",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeGlob;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeGlob;",
                    false);
        } else if (lvalueContext == RuntimeContextType.LIST) {
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "pushLocalVariable",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                    false);
        } else {
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "pushLocalVariable",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }

        // If this is a declared reference and not void context, create and return a reference
        if (isDeclaredReference && emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                    "createReference",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        EmitOperator.handleVoidContext(emitterVisitor);
    }

    private static void emitLocalDereferenceCheck(EmitterVisitor emitterVisitor, Node operand) {
        if (operand instanceof ListNode list) {
            for (Node child : list.elements) {
                emitLocalDereferenceCheck(emitterVisitor, child);
            }
            return;
        }
        if (!(operand instanceof OperatorNode outer) || !"$@%".contains(outer.operator)) {
            return;
        }
        Node source = outer.operand;
        if (!(source instanceof OperatorNode) && !(source instanceof BlockNode)) {
            return;
        }
        source.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                "rejectLocalizeThroughReference",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                false);
    }

    private static boolean isKeyValueSlice(Node node) {
        if (node instanceof ListNode list && list.elements.size() == 1) {
            return isKeyValueSlice(list.elements.getFirst());
        }
        return node instanceof BinaryOperatorNode access
                && (access.operator.equals("{") || access.operator.equals("["))
                && access.left instanceof OperatorNode sigil
                && sigil.operator.equals("%");
    }

    private static String keyValueSliceDescription(Node node) {
        while (node instanceof ListNode list && list.elements.size() == 1) node = list.elements.getFirst();
        return node instanceof BinaryOperatorNode access && access.operator.equals("[")
                ? "index/value array slice" : "key/value hash slice";
    }

}
