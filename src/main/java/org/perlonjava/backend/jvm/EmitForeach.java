package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.LValueVisitor;
import org.perlonjava.frontend.analysis.RegexUsageDetector;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

public class EmitForeach {
    // Feature flags for control flow implementation
    //
    // WHAT THIS WOULD DO IF ENABLED:
    // After a foreach loop body executes, if a subroutine call returned a RuntimeControlFlowList
    // (marked with last/next/redo/goto), execution jumps to a controlFlowHandler that:
    // 1. Checks the control flow type (LAST/NEXT/REDO/GOTO/TAILCALL)
    // 2. Checks if the label matches this loop
    // 3. If match: jumps to the appropriate loop label (lastLabel/nextLabel/redoLabel/gotoLabel)
    // 4. If no match: propagates to parent loop's handler (for nested loops)
    // 5. If no parent: returns to caller with the marked list
    //
    // WHY IT'S DISABLED:
    // Loop handlers are only reachable via call-site checks (ENABLE_CONTROL_FLOW_CHECKS).
    // Without call-site checks jumping to the handler, this code is unreachable (dead code).
    // Dead code can confuse ASM's frame computation and cause verification errors.
    //
    // DEPENDENCY:
    // This flag MUST remain false until ENABLE_CONTROL_FLOW_CHECKS in EmitSubroutine.java
    // is fixed and enabled. See comments there for investigation steps.
    //
    // CURRENT WORKAROUND:
    // Marked returns propagate through normal return paths all the way to the top level.
    // Local control flow (within the same loop) still uses fast JVM GOTO instructions.
    private static final boolean ENABLE_LOOP_HANDLERS = false;

    // Set to true to enable debug output for loop control flow
    private static final boolean DEBUG_LOOP_CONTROL_FLOW = false;

    /**
     * Emits a foreach source before the loop localizes its topic.
     *
     * <p>A scalar assignment is an assignable foreach source in Perl.  Its
     * ordinary expression result is the value returned by STORE, which is a
     * copy for tied scalars; the iterator instead needs the left-hand cell so
     * its topic remains tied.  Evaluate that assignment exactly once, then
     * emit the scalar lvalue as the singleton source.  Other sources retain
     * the normal list behaviour and slice handling.</p>
     */
    public static void emitForeachSource(EmitterVisitor emitterVisitor, Node source) {
        source.setAnnotation("foreachSource", true);
        try {
            if (source instanceof BinaryOperatorNode assignment
                    && assignment.operator.equals("=")
                    && LValueVisitor.getContext(assignment.left) == RuntimeContextType.SCALAR) {
                assignment.accept(emitterVisitor.with(RuntimeContextType.VOID));
                assignment.left.accept(emitterVisitor.with(RuntimeContextType.LVALUE));
            } else if (isIndexValueArraySliceLvalueSub(source)) {
                source.accept(emitterVisitor.with(RuntimeContextType.LVALUE_LIST));
            } else {
                source.accept(emitterVisitor.with(RuntimeContextType.LIST));
            }
        } finally {
            source.setAnnotation("foreachSource", false);
        }
    }

    private static boolean isIndexValueArraySliceLvalueSub(Node node) {
        while (node instanceof ListNode list && list.elements.size() == 1) node = list.elements.getFirst();
        return node instanceof BinaryOperatorNode call && call.left instanceof OperatorNode codeOp
                && codeOp.operator.equals("&")
                && codeOp.getAnnotation("parseTimeCodeRef") instanceof RuntimeScalar ref
                && ref.value instanceof RuntimeCode code && code.returnsIndexValueArraySlice;
    }

    private static void pushGotoLabelsForBlock(EmitterVisitor emitterVisitor, BlockNode blockNode) {
        // Pre-register labels for forward/backward goto inside this block.
        // BlockNode.labels contains labels visible in this block scope (including statement labels
        // like `NEXT:` that can be goto targets).
        for (int i = 0; i < blockNode.labels.size(); i++) {
            emitterVisitor.ctx.javaClassInfo.pushGotoLabels(blockNode.labels.get(i), new Label());
        }
        // Some labels may appear as explicit LabelNode statements.
        for (Node element : blockNode.elements) {
            if (element instanceof LabelNode labelNode) {
                emitterVisitor.ctx.javaClassInfo.pushGotoLabels(labelNode.label, new Label());
            }
        }
    }

    private static void popGotoLabelsForBlock(EmitterVisitor emitterVisitor, BlockNode blockNode) {
        // Pop in reverse order of pushes above.
        for (Node element : blockNode.elements) {
            if (element instanceof LabelNode) {
                emitterVisitor.ctx.javaClassInfo.popGotoLabels();
            }
        }
        for (int i = 0; i < blockNode.labels.size(); i++) {
            emitterVisitor.ctx.javaClassInfo.popGotoLabels();
        }
    }

    private static String extractSimpleVariableName(Node node) {
        // Handle wrappers introduced by declared_refs and/or refaliasing.
        // Examples we need to support:
        // - $x / @x / %x
        // - \$x / \@x / \%x
        // - my $x / state $x / our $x / local $x
        // - my \$x (declared_refs)
        if (node instanceof OperatorNode opNode) {
            if (opNode.getBooleanAnnotation("isDeclaredReference")
                    && opNode.getAnnotation("declaredReferenceOriginalSigil") instanceof String sigil
                    && opNode.operand instanceof IdentifierNode idNode) {
                return sigil + idNode.name;
            }
            String op = opNode.operator;
            if ("my".equals(op) || "state".equals(op) || "our".equals(op) || "local".equals(op)) {
                return extractSimpleVariableName(opNode.operand);
            }
            if ("\\".equals(op)) {
                return extractSimpleVariableName(opNode.operand);
            }
            if ("$".equals(op) || "@".equals(op) || "%".equals(op)) {
                if (opNode.operand instanceof IdentifierNode idNode) {
                    return op + idNode.name;
                }
            }
        }
        return null;
    }

    private static void emitActiveLexicalBind(
            EmitterVisitor emitterVisitor, int cellSlot, String variableName, int tokenIndex) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        mv.visitVarInsn(Opcodes.ALOAD, cellSlot);
        Node codeRef = new OperatorNode("__SUB__", null, tokenIndex);
        codeRef.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        mv.visitLdcInsn(variableName);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "bindActiveLexical",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)V",
                false);
    }

    public static void emitFor1(EmitterVisitor emitterVisitor, For1Node node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 start");

        Node variableNode = node.variable;

        // Check if the loop variable is a complex lvalue expression like $$f or ${*$f}
        // If so, emit as while loop with explicit assignment to avoid ASM frame issues
        if (variableNode instanceof OperatorNode opNode && opNode.operator.equals("$")
                && !(opNode.operand instanceof IdentifierNode)) {

            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 emitting complex lvalue as while loop");
            emitFor1AsWhileLoop(emitterVisitor, node);
            return;
        }

        MethodVisitor mv = emitterVisitor.ctx.mv;
        Label loopStart = new Label();
        Label loopEnd = new Label();
        Label continueLabel = new Label();

        // Pre-evaluate the list in the enclosing scope so that any 'my' declarations
        // in the list expression (e.g., "EXPR foreach my @values = @_") are registered
        // in the enclosing scope, not trapped inside the for loop's inner scope.
        // In Perl, the list in a foreach is always evaluated once in the enclosing scope.
        int preEvalListLocal = -1;
        int foreachSourceOwnerDepth = -1;
        if (node.preEvaluatedArrayIndex < 0) {
            // A key/value hash slice used as a foreach source supplies its
            // values only.  Keep this marker narrowly scoped to emission so
            // ordinary %hash{...} expressions still return key/value pairs.
            emitForeachSource(emitterVisitor, node.list);
            preEvalListLocal = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            mv.visitVarInsn(Opcodes.ASTORE, preEvalListLocal);
            foreachSourceOwnerDepth = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            mv.visitVarInsn(Opcodes.ALOAD, preEvalListLocal);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "pushForeachSourceOwners",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)I",
                    false);
            mv.visitVarInsn(Opcodes.ISTORE, foreachSourceOwnerDepth);
        } else if (node.preEvaluatedForeachSourceOwnerDepthIndex >= 0) {
            foreachSourceOwnerDepth = node.preEvaluatedForeachSourceOwnerDepthIndex;
        } else {
            foreachSourceOwnerDepth = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            mv.visitVarInsn(Opcodes.ALOAD, node.preEvaluatedArrayIndex);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "pushForeachSourceOwners",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)I",
                    false);
            mv.visitVarInsn(Opcodes.ISTORE, foreachSourceOwnerDepth);
        }

        int scopeIndex = emitterVisitor.ctx.symbolTable.enterScope();

        // Check if the variable is global. Reference-alias loop variables
        // retain their sigil inside a leading backslash.
        boolean loopVariableIsGlobal = false;
        String globalVarName = null;
        Node globalVariableNode = variableNode;
        if (globalVariableNode instanceof OperatorNode referenceOp
                && referenceOp.operator.equals("\\")) {
            globalVariableNode = referenceOp.operand;
        }
        if (globalVariableNode instanceof OperatorNode opNode
                && (opNode.operator.equals("$") || opNode.operator.equals("@") || opNode.operator.equals("%"))) {
            if (opNode.operand instanceof IdentifierNode idNode) {
                String varName = opNode.operator + idNode.name;
                SymbolTable.SymbolEntry entry = emitterVisitor.ctx.symbolTable.getSymbolEntry(varName);
                if (entry != null && "our".equals(entry.decl())) {
                    loopVariableIsGlobal = true;
                    String perlPackage = entry.perlPackage() != null
                            ? entry.perlPackage()
                            : emitterVisitor.ctx.symbolTable.getCurrentPackage();
                    globalVarName = NameNormalizer.normalizeVariableName(idNode.name, perlPackage);
                } else if (entry == null || idNode.name.equals("_")) {
                    loopVariableIsGlobal = true;
                    globalVarName = NameNormalizer.normalizeVariableName(
                            idNode.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
                }
            }
        }

        boolean isDeclaredInFor = false;

        // First declare the variables if it's a my/our operator
        if (variableNode instanceof OperatorNode opNode &&
                (opNode.operator.equals("my") || opNode.operator.equals("our"))) {
            isDeclaredInFor = true;
            boolean isWarningEnabled = Warnings.warningManager.isWarningEnabled("redefine");
            if (isWarningEnabled) {
                // turn off "masks earlier declaration" warning
                Warnings.warningManager.setWarningState("redefine", false);
            }
            // emit the variable declarations
            variableNode.accept(emitterVisitor.with(RuntimeContextType.VOID));
            // Use the variable node without the declaration for codegen, but do not mutate the AST.
            variableNode = opNode.operand;

            // `foreach my \$x (...)` is represented as a declared-reference
            // annotation on the declaration, rather than as a literal leading
            // backslash node. Preserve that distinction for the iteration
            // lowering: declared references must validate and bind each input
            // reference, not receive ordinary foreach assignment.
            if (opNode.getBooleanAnnotation("isDeclaredReference")
                    && variableNode instanceof OperatorNode declaredReferenceTarget) {
                variableNode = new OperatorNode("\\", declaredReferenceTarget,
                        declaredReferenceTarget.tokenIndex);
            }

            if (opNode.operator.equals("my") && variableNode instanceof OperatorNode declVar
                    && declVar.operator.equals("$") && declVar.operand instanceof IdentifierNode declId) {
                String varName = declVar.operator + declId.name;
                int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
                if (varIndex == -1) {
                    varIndex = emitterVisitor.ctx.symbolTable.addVariable(varName, "my", declVar);
                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "<init>",
                            "()V",
                            false);
                    mv.visitVarInsn(Opcodes.ASTORE, varIndex);
                }
            }

            if (isWarningEnabled) {
                // restore warnings
                Warnings.warningManager.setWarningState("redefine", true);
            }

            // Reset global variable check after rewriting
            if (opNode.operator.equals("our") && variableNode instanceof OperatorNode declVar
                    && declVar.operator.equals("$") && declVar.operand instanceof IdentifierNode declId) {
                // For 'our' variables, the loop should set the global variable, not a local slot.
                // 'our' creates a lexical alias to a package global, so for loop iteration
                // we need to use aliasGlobalVariable to properly bind each element.
                loopVariableIsGlobal = true;
                globalVarName = NameNormalizer.normalizeVariableName(
                        declId.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
            } else {
                loopVariableIsGlobal = false;
            }
        }

        if (variableNode instanceof OperatorNode opNode &&
                opNode.operator.equals("state") && opNode.operand instanceof OperatorNode declVar
                && declVar.operator.equals("$") && declVar.operand instanceof IdentifierNode declId) {
            isDeclaredInFor = true;
            variableNode.accept(emitterVisitor.with(RuntimeContextType.VOID));
            variableNode = opNode.operand;
            String varName = declVar.operator + declId.name;
            int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
            if (varIndex == -1) {
                varIndex = emitterVisitor.ctx.symbolTable.addVariable(varName, "state", declVar);
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "<init>",
                        "()V",
                        false);
                mv.visitVarInsn(Opcodes.ASTORE, varIndex);
            }
        }

        // Handle reference aliasing: for \$x (...), for \@x (...), for \%x (...)
        // We need to save the original value and restore it after the loop
        boolean isReferenceAliasing = false;
        int savedValueIndex = -1;
        Node actualVariable = variableNode;

        if (variableNode instanceof OperatorNode opNode && opNode.operator.equals("\\")) {
            isReferenceAliasing = true;
            actualVariable = opNode.operand; // Get the actual variable ($x, @x, %x)

            // `for \my $x (...)` retains the declaration beneath the
            // reference operator.  Lower it to its sigil target just like
            // `for \$x (...)`, so the reference validator is selected for
            // every list element (including sparse-array undef slots).
            if (actualVariable instanceof OperatorNode declaration
                    && (declaration.operator.equals("my") || declaration.operator.equals("our")
                    || declaration.operator.equals("state"))
                    && declaration.operand instanceof OperatorNode sigil) {
                // The leading reference keeps the declaration nested instead
                // of visiting it through the normal `for my ...` path above.
                // Materialize that lexical slot before compiling the body so
                // `for \\my @x` shadows an earlier package @x rather than
                // continuing to resolve @x through the outer symbol table.
                declaration.accept(emitterVisitor.with(RuntimeContextType.VOID));
                isDeclaredInFor = true;
                actualVariable = sigil;
            }

            // Allocate a temporary variable to save the current value
            savedValueIndex = emitterVisitor.ctx.symbolTable.allocateLocalVariable();

            // Load and save the current value of the variable
            if (actualVariable instanceof OperatorNode innerOp && innerOp.operand instanceof IdentifierNode) {
                String varName = innerOp.operator + ((IdentifierNode) innerOp.operand).name;
                int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);

                // `our` has a lexical symbol-table entry, but its storage is
                // still the package slot. The package classification must
                // take precedence over the local-slot index here.
                if (varIndex != -1 && !loopVariableIsGlobal) {
                    // Local variable - save its current value
                    // For scalars, arrays, and hashes, just save a reference to the current value
                    mv.visitVarInsn(Opcodes.ALOAD, varIndex);

                    // Create a shallow copy/reference based on type
                    if (innerOp.operator.equals("$")) {
                        // Scalar: create a copy
                        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                "createReference",
                                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    } else if (innerOp.operator.equals("@")) {
                        // Array: save the reference as-is (it's already a RuntimeArray)
                        // We'll restore the array reference itself, not make a copy
                    } else if (innerOp.operator.equals("%")) {
                        // Hash: save the reference as-is (it's already a RuntimeHash)
                    }

                    mv.visitVarInsn(Opcodes.ASTORE, savedValueIndex);
                    if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 ref-alias: saved local var " + varName + " to index " + savedValueIndex);
                } else {
                    // Global variable - save its current value
                    String globalName = globalVarName != null
                            ? globalVarName
                            : NameNormalizer.normalizeVariableName(
                                    ((IdentifierNode) innerOp.operand).name,
                                    emitterVisitor.ctx.symbolTable.getCurrentPackage());
                    mv.visitLdcInsn(globalName);

                    if (innerOp.operator.equals("$")) {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "getGlobalVariable",
                                "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                "createReference",
                                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    } else if (innerOp.operator.equals("@")) {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "getGlobalArray",
                                "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;",
                                false);
                    } else if (innerOp.operator.equals("%")) {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "getGlobalHash",
                                "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;",
                                false);
                    }

                    mv.visitVarInsn(Opcodes.ASTORE, savedValueIndex);
                    if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 ref-alias: saved global var " + globalName + " to index " + savedValueIndex);
                }
            }

            // Use the actual variable (without the \ operator) for the rest of the loop
            variableNode = actualVariable;
        }

        // For global $_ as loop variable, we need to:
        // 1. Evaluate the list first (before any localization takes effect)
        // 2. For statement modifiers: localize $_ ourselves
        // 3. Iterate over the pre-evaluated list
        //
        // This handles cases like: for (split(//, $_)) where the outer context
        // may have already localized $_, making it undef when we evaluate the list.
        boolean isStatementModifier = !node.useNewScope;
        boolean isGlobalUnderscore = node.needsArrayOfAlias ||
                (loopVariableIsGlobal && globalVarName != null &&
                        (globalVarName.equals("main::_") || globalVarName.endsWith("::_")));
        // The iterator alias itself is the temporary localization for $_.
        // Calling GlobalRuntimeScalar.makeLocal here would invoke STORE on a
        // tied $_ before the first iterator value is installed.
        boolean needLocalizeUnderscore = false;

        int savedLoopVarIndex = -1;
        boolean needSaveRestoreLexicalLoopVar = !isDeclaredInFor && !isReferenceAliasing
                && !loopVariableIsGlobal && variableNode instanceof OperatorNode;
        if (needSaveRestoreLexicalLoopVar) {
            String varName = extractSimpleVariableName(variableNode);
            if (varName != null) {
                int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
                if (varIndex >= 0) {
                    savedLoopVarIndex = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    mv.visitVarInsn(Opcodes.ALOAD, varIndex);
                    mv.visitVarInsn(Opcodes.ASTORE, savedLoopVarIndex);
                } else {
                    needSaveRestoreLexicalLoopVar = false;
                }
            } else {
                needSaveRestoreLexicalLoopVar = false;
            }
        }

        boolean needLocalizeGlobalLoopVar = !isDeclaredInFor && !isReferenceAliasing
                && loopVariableIsGlobal && globalVarName != null && !isGlobalUnderscore
                && !(globalVarName.equals("main::_") || globalVarName.endsWith("::_"));

        // Allocate variable to track dynamic variable stack level for localization
        int dynamicIndex = -1;
        int savedGlobalUnderscoreIndex = -1;
        if (needLocalizeUnderscore || needLocalizeGlobalLoopVar) {
            dynamicIndex = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            mv.visitVarInsn(Opcodes.ALOAD,
                    emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "getLocalLevel",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)I",
                    false);
            mv.visitVarInsn(Opcodes.ISTORE, dynamicIndex);
        }

        if (needLocalizeGlobalLoopVar && globalVarName != null
                && !(globalVarName.equals("main::_") || globalVarName.endsWith("::_"))) {
            mv.visitLdcInsn(globalVarName);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalRuntimeScalar",
                    "makeLocal",
                    "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            mv.visitInsn(Opcodes.POP);
        }

        // An implicit global $_ is dynamically aliased to each iterator item.
        // Save the original slot so a tied $_ is restored after the loop rather
        // than being left replaced by the last plain iterator scalar.
        if (isGlobalUnderscore && loopVariableIsGlobal && !isReferenceAliasing
                && !needLocalizeUnderscore && globalVarName != null) {
            savedGlobalUnderscoreIndex = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            mv.visitLdcInsn(globalVarName);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "getGlobalVariable",
                    "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            mv.visitVarInsn(Opcodes.ASTORE, savedGlobalUnderscoreIndex);
        }

        Local.localRecord localRecord = Local.localSetup(emitterVisitor.ctx, node, mv, true);

        int iteratorIndex = emitterVisitor.ctx.symbolTable.allocateLocalVariable();

        // Check if the list was pre-evaluated by EmitBlock (for nested for loops with local $_)
        if (node.preEvaluatedArrayIndex >= 0) {
            // Use the pre-evaluated array that was stored before local $_ was emitted
            mv.visitVarInsn(Opcodes.ALOAD, node.preEvaluatedArrayIndex);

            // For statement modifiers, localize $_ ourselves
            if (needLocalizeUnderscore && !isGlobalUnderscore) {
                mv.visitLdcInsn(globalVarName);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalRuntimeScalar",
                        "makeLocal",
                        "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
                mv.visitInsn(Opcodes.POP);  // Discard the returned scalar
            }

            // Preserve live membership for an array while retaining snapshot
            // iteration for non-array list expressions and tied arrays.
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                    "foreachAliasIterator", "()Ljava/util/Iterator;", false);
            mv.visitVarInsn(Opcodes.ASTORE, iteratorIndex);
        } else if (isGlobalUnderscore) {
            // Global $_ as loop variable: use pre-evaluated list (evaluated in enclosing scope)
            // This preserves aliasing semantics while ensuring list is evaluated before any
            // parent block's local $_ takes effect (e.g., in nested for loops)
            mv.visitVarInsn(Opcodes.ALOAD, preEvalListLocal);

            // For statement modifiers, localize $_ ourselves
            if (needLocalizeUnderscore && !isGlobalUnderscore) {
                mv.visitLdcInsn(globalVarName);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalRuntimeScalar",
                        "makeLocal",
                        "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
                mv.visitInsn(Opcodes.POP);  // Discard the returned scalar
            }

            // IMPORTANT: avoid materializing huge ranges.
            // PerlRange.setArrayOfAlias() currently expands to a full list, which can OOM
            // in Benchmark.pm (for (1..$n) with large $n).
            Label notRangeLabel = new Label();
            Label afterIterLabel = new Label();
            mv.visitInsn(Opcodes.DUP);
            mv.visitTypeInsn(Opcodes.INSTANCEOF, "org/perlonjava/runtime/runtimetypes/PerlRange");
            mv.visitJumpInsn(Opcodes.IFEQ, notRangeLabel);

            // Range: iterate directly.
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase", "iterator", "()Ljava/util/Iterator;", false);
            mv.visitVarInsn(Opcodes.ASTORE, iteratorIndex);
            mv.visitJumpInsn(Opcodes.GOTO, afterIterLabel);

            // Non-range: preserve aliases and live membership for an actual array.
            mv.visitLabel(notRangeLabel);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                    "foreachAliasIterator", "()Ljava/util/Iterator;", false);
            mv.visitVarInsn(Opcodes.ASTORE, iteratorIndex);

            mv.visitLabel(afterIterLabel);
        } else {
            // Standard path: use pre-evaluated list (evaluated in enclosing scope)
            mv.visitVarInsn(Opcodes.ALOAD, preEvalListLocal);

            // IMPORTANT: avoid materializing huge ranges.
            // Even for lexical loop variables, ranges should use lazy iteration
            // to avoid OOM with large ranges like (1..50_000_000).
            Label notRangeLabel = new Label();
            Label afterIterLabel = new Label();
            mv.visitInsn(Opcodes.DUP);
            mv.visitTypeInsn(Opcodes.INSTANCEOF, "org/perlonjava/runtime/runtimetypes/PerlRange");
            mv.visitJumpInsn(Opcodes.IFEQ, notRangeLabel);

            // Range: iterate directly without materializing.
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase", "iterator", "()Ljava/util/Iterator;", false);
            mv.visitVarInsn(Opcodes.ASTORE, iteratorIndex);
            mv.visitJumpInsn(Opcodes.GOTO, afterIterLabel);

            // Non-range: use standard iterator.
            mv.visitLabel(notRangeLabel);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase", "iterator", "()Ljava/util/Iterator;", false);
            mv.visitVarInsn(Opcodes.ASTORE, iteratorIndex);

            mv.visitLabel(afterIterLabel);
        }

        int loopVarIndex = -1;
        String loopVarName = null;
        java.util.List<Integer> multiVarAliasHeldIndices = new java.util.ArrayList<>();

        int foreachRegexStateLocal = -1;
        if (node.body instanceof BlockNode bodyBlock && RegexUsageDetector.containsRegexOperation(bodyBlock)) {
            foreachRegexStateLocal = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RegexState");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RegexState", "<init>", "()V", false);
            mv.visitVarInsn(Opcodes.ASTORE, foreachRegexStateLocal);
        }

        if (variableNode instanceof ListNode varList) {
            for (Node varNode : varList.elements) {
                boolean declaredReference = varNode instanceof OperatorNode op
                        && op.getBooleanAnnotation("isDeclaredReference");
                if (declaredReference) {
                    multiVarAliasHeldIndices.add(-1);
                } else {
                    int heldIndex = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                    multiVarAliasHeldIndices.add(heldIndex);
                    mv.visitInsn(Opcodes.ACONST_NULL);
                    mv.visitVarInsn(Opcodes.ASTORE, heldIndex);
                }
            }
        }

        mv.visitLabel(loopStart);

        // Check for pending signals (alarm, etc.) at loop entry
        EmitStatement.emitSignalCheck(mv);

        // Check if iterator has more elements
        mv.visitVarInsn(Opcodes.ALOAD, iteratorIndex);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        mv.visitJumpInsn(Opcodes.IFEQ, loopEnd);

        // Handle multiple variables case
        if (variableNode instanceof ListNode varList) {
            for (int i = 0; i < varList.elements.size(); i++) {
                Node varNode = varList.elements.get(i);
                String varName = varNode instanceof OperatorNode op ? extractSimpleVariableName(op) : null;
                int varIndex = varName == null ? -1
                        : emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
                boolean declaredReference = varNode instanceof OperatorNode op
                        && op.getBooleanAnnotation("isDeclaredReference");
                int heldIndex = multiVarAliasHeldIndices.get(i);
                if (heldIndex >= 0) {
                    mv.visitVarInsn(Opcodes.ALOAD, heldIndex);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "releaseForeachAliasHold",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                            false);
                    mv.visitInsn(Opcodes.ACONST_NULL);
                    mv.visitVarInsn(Opcodes.ASTORE, heldIndex);
                }
                Label hasValueLabel = new Label();
                Label endValueLabel = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, iteratorIndex);
                mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
                mv.visitJumpInsn(Opcodes.IFNE, hasValueLabel);

                // No more elements - assign undef
                EmitOperator.emitUndef(mv);
                mv.visitJumpInsn(Opcodes.GOTO, endValueLabel);

                // Has more elements - get next value
                mv.visitLabel(hasValueLabel);
                mv.visitVarInsn(Opcodes.ALOAD, iteratorIndex);
                mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
                mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitLabel(endValueLabel);
                // Padding is the same read-only undef rvalue as an explicit
                // undef in the source list, not a writable loop temporary.
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/ReadOnlyAlias",
                        "forForeach",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);

                // Assign to variable
                if (varNode instanceof OperatorNode operatorNode) {
                    if (varName == null) {
                        continue;
                    }
                    if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 multi var name:" + varName + " index:" + varIndex);
                    if (declaredReference
                            && operatorNode.getAnnotation("declaredReferenceOriginalSigil") instanceof String sigil) {
                        String method = switch (sigil) {
                            case "$" -> "foreachScalarReference";
                            case "@" -> "foreachArrayReference";
                            case "%" -> "foreachHashReference";
                            default -> null;
                        };
                        if (method != null) {
                            String descriptor = switch (sigil) {
                                case "@" -> "()Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;";
                                case "%" -> "()Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;";
                                default -> "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;";
                            };
                            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar", method,
                                    descriptor, false);
                        }
                    }
                    if (heldIndex >= 0) {
                        mv.visitInsn(Opcodes.DUP);
                        mv.visitVarInsn(Opcodes.ASTORE, heldIndex);
                    }
                    mv.visitVarInsn(Opcodes.ASTORE, varIndex);
                    if (heldIndex >= 0) {
                        mv.visitVarInsn(Opcodes.ALOAD, heldIndex);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "retainForeachAliasHold",
                                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                                false);
                        mv.visitVarInsn(Opcodes.ASTORE, heldIndex);
                    }
                }
            }
        } else {
            // Original single variable case
            mv.visitVarInsn(Opcodes.ALOAD, iteratorIndex);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/ReadOnlyAlias",
                    "forForeach",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);

            // Reference-alias loop variables bind to the referenced cell, not
            // to the RuntimeScalar that holds the reference.
            if (isReferenceAliasing && actualVariable instanceof OperatorNode innerOp) {
                // The validation below is emitted directly rather than through
                // a child node visitor.  Give it the iterator variable's COP
                // so runtime errors retain the iterator's #line location.
                ByteCodeSourceMapper.setDebugInfoLineNumber(emitterVisitor.ctx, innerOp.getIndex());
                if (innerOp.operator.equals("$")) {
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "foreachScalarReference",
                            "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                } else if (innerOp.operator.equals("@")) {
                    // Array: dereference scalar to get RuntimeArray
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "foreachArrayReference",
                            "()Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;",
                            false);
                } else if (innerOp.operator.equals("%")) {
                    // Hash: dereference scalar to get RuntimeHash
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "foreachHashReference",
                            "()Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;",
                            false);
                }
            }

            if (loopVariableIsGlobal) {
                // Global variable assignment
                mv.visitLdcInsn(globalVarName);
                mv.visitInsn(Opcodes.SWAP); // Stack: globalVarName, iteratorValue

                if (isReferenceAliasing && actualVariable instanceof OperatorNode innerOp) {
                    if (innerOp.operator.equals("@")) {
                        // Replace the package array slot for this iteration.
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "aliasGlobalArray",
                                "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;)V",
                                false);
                    } else if (innerOp.operator.equals("%")) {
                        // Replace the package hash slot for this iteration.
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "aliasGlobalHash",
                                "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;)V",
                                false);
                    } else {
                        // Scalar: replace the package scalar slot for this
                        // iteration, then restore it after the loop.
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "aliasGlobalVariable",
                                "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                                false);
                    }
                } else {
                    // Non-reference-aliasing case: use aliasGlobalVariable
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "aliasForeachGlobalVariable",
                            "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                            false);
                }
            } else if (variableNode instanceof OperatorNode operatorNode) {
                // Local variable case
                String varName = extractSimpleVariableName(operatorNode);
                if (varName == null) {
                    // Unsupported variable shape; skip assignment rather than failing compilation.
                } else {
                    loopVarIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);
                    loopVarName = varName;
                    if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 single var name:" + varName + " index:" + loopVarIndex);
                    mv.visitVarInsn(Opcodes.ASTORE, loopVarIndex);
                    emitActiveLexicalBind(emitterVisitor, loopVarIndex, varName, operatorNode.tokenIndex);
                }
            }
        }

        Label redoLabel = new Label();
        mv.visitLabel(redoLabel);

        // Create control flow handler label
        Label controlFlowHandler = new Label();

        LoopLabels currentLoopLabels = new LoopLabels(
                node.labelName,
                continueLabel,
                redoLabel,
                loopEnd,
                RuntimeContextType.VOID);
        currentLoopLabels.controlFlowHandler = controlFlowHandler;

        emitterVisitor.ctx.javaClassInfo.pushLoopLabels(currentLoopLabels);

        EmitterVisitor voidVisitor = emitterVisitor.with(RuntimeContextType.VOID);
        Local.localRecord bodyLocalRecordForContinue = new Local.localRecord(false, -1);
        boolean bodyEndsInDefer = false;
        if (node.body instanceof BlockNode blockNode) {
            int bodyScopeIndex = emitterVisitor.ctx.symbolTable.enterScope();
            currentLoopLabels.cleanupScopeIndex = bodyScopeIndex;
            Local.localRecord bodyLocalRecord = Local.localSetup(emitterVisitor.ctx, blockNode, mv, true);
            bodyLocalRecordForContinue = bodyLocalRecord;
            if (bodyLocalRecord.needsCleanup()) {
                currentLoopLabels.dynamicLocalLevelSlot = bodyLocalRecord.dynamicIndex();
            }

            pushGotoLabelsForBlock(emitterVisitor, blockNode);

            // emitFor1 expands a BlockNode inline instead of delegating to
            // EmitBlock.  Preserve the synthetic switch boundary that an
            // implicit-$_ foreach needs for `when`: its synthesized `last`
            // finishes this iteration's dispatch, while source loop control
            // continues to select currentLoopLabels.
            Label topicalizerEnd = null;
            boolean topicalizerLoopBody = blockNode.getBooleanAnnotation("topicalizerLoopBody");
            if (topicalizerLoopBody) {
                topicalizerEnd = new Label();
                LoopLabels topicalizerLabels = new LoopLabels(
                        null, topicalizerEnd, topicalizerEnd, topicalizerEnd,
                        RuntimeContextType.VOID, false, false);
                topicalizerLabels.implicitWhenTarget = true;
                emitterVisitor.ctx.javaClassInfo.pushLoopLabels(topicalizerLabels);
            }

            java.util.List<Node> list = blockNode.elements;
            int lastNonNullIndex = -1;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i) != null) {
                    lastNonNullIndex = i;
                    break;
                }
            }
            bodyEndsInDefer = lastNonNullIndex >= 0
                    && list.get(lastNonNullIndex) instanceof DeferNode;

            int savedStatementTokenIndex = emitterVisitor.ctx.javaClassInfo.statementTokenIndex;
            for (int i = 0; i < list.size(); i++) {
                Node element = list.get(i);
                if (element == null) {
                    continue;
                }

                ByteCodeSourceMapper.setDebugInfoLineNumber(emitterVisitor.ctx, element.getIndex());
                // Perl attaches one COP per statement; publish this statement's COP
                // token so calls inside it report the statement's line (see EmitBlock).
                if (!(element instanceof org.perlonjava.frontend.astnode.AbstractNode scoped
                        && scoped.getBooleanAnnotation("inheritEnclosingCopline"))) {
                    emitterVisitor.ctx.javaClassInfo.statementTokenIndex =
                            element instanceof org.perlonjava.frontend.astnode.AbstractNode stmtNode
                                    && stmtNode.getAnnotation("statementStartIndex") instanceof Integer start
                                    && start > 0
                                    ? start
                                    : -1;
                }
                element.accept(voidVisitor);
                EmitBlock.emitPostStatementLexicalRestore(mv, element);

                // EmitBlock performs this flush between statements, but foreach
                // expands its block inline. Retire call-result temporaries here
                // so a returned reference does not keep its bless mortal owner
                // through the next statement or loop iteration.
                if (i < lastNonNullIndex) {
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/MortalList",
                            "flushStatementBoundary",
                            "()V",
                            false);
                }

                // Check RuntimeControlFlowRegistry after each statement, so that
                // eval q{ next; } stops the loop iteration immediately.
                emitRegistryCheck(mv, currentLoopLabels, redoLabel, continueLabel, loopEnd);
            }
            emitterVisitor.ctx.javaClassInfo.statementTokenIndex = savedStatementTokenIndex;

            if (topicalizerLoopBody) {
                mv.visitLabel(topicalizerEnd);
                emitterVisitor.ctx.javaClassInfo.popLoopLabels();
            }

            popGotoLabelsForBlock(emitterVisitor, blockNode);

            if (!bodyEndsInDefer) {
                Local.localTeardown(bodyLocalRecord, mv,
                        emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
            }
            EmitStatement.emitScopeExitNullStores(emitterVisitor.ctx, bodyScopeIndex, true);
            emitterVisitor.ctx.symbolTable.exitScope(bodyScopeIndex);
        } else {
            node.body.accept(voidVisitor);
        }

        // Final check for non-local control flow.
        emitRegistryCheck(mv, currentLoopLabels, redoLabel, continueLabel, loopEnd);

        mv.visitLabel(continueLabel);

        if (node.continueBlock != null) {
            node.continueBlock.accept(emitterVisitor.with(RuntimeContextType.VOID));
            // Check registry again after continue block
            emitRegistryCheck(mv, currentLoopLabels, redoLabel, loopStart, loopEnd);
        }

        // The body scope remains dynamically active through the continue block
        // on normal fallthrough.  next/last/redo still perform their own
        // explicit scope cleanup before transferring control.
        if (bodyEndsInDefer && bodyLocalRecordForContinue.needsCleanup()) {
            // The bodyLocalRecord was captured while compiling the body; its
            // teardown belongs after continue, once the loop iteration exits.
            Local.localTeardown(bodyLocalRecordForContinue, mv,
                    emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
        }

        mv.visitJumpInsn(Opcodes.GOTO, loopStart);

        // Keep this loop visible while compiling its continue block. Perl's
        // next from within continue targets the same continue entry again;
        // popping here early incorrectly compiled it as non-local control
        // flow and could return from the generated method without TAP output.
        LoopLabels poppedLabels = emitterVisitor.ctx.javaClassInfo.popLoopLabels();

        mv.visitLabel(loopEnd);

        for (int index : multiVarAliasHeldIndices) {
            if (index < 0) continue;
            mv.visitVarInsn(Opcodes.ALOAD, index);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "releaseForeachAliasHold",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                    false);
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, index);
        }

        if (foreachRegexStateLocal >= 0) {
            mv.visitVarInsn(Opcodes.ALOAD, foreachRegexStateLocal);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RegexState", "restore", "()V", false);
        }

        if (savedLoopVarIndex >= 0 && loopVarIndex >= 0) {
            mv.visitVarInsn(Opcodes.ALOAD, savedLoopVarIndex);
            mv.visitVarInsn(Opcodes.ASTORE, loopVarIndex);
        } else if (loopVarIndex >= 0) {
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "<init>",
                    "()V",
                    false);
            mv.visitVarInsn(Opcodes.ASTORE, loopVarIndex);
        }
        if (loopVarIndex >= 0 && loopVarName != null) {
            emitActiveLexicalBind(emitterVisitor, loopVarIndex, loopVarName, node.tokenIndex);
        }

        // Restore the original value for reference aliasing: for \$x (...), for \@x (...), for \%x (...)
        if (isReferenceAliasing && savedValueIndex != -1) {
            if (actualVariable instanceof OperatorNode innerOp && innerOp.operand instanceof IdentifierNode) {
                String varName = innerOp.operator + ((IdentifierNode) innerOp.operand).name;
                int varIndex = emitterVisitor.ctx.symbolTable.getVariableIndex(varName);

                // Load the saved value
                mv.visitVarInsn(Opcodes.ALOAD, savedValueIndex);

                if (innerOp.operator.equals("$")) {
                    // Scalar: dereference it to get the original value
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "scalarDeref",
                            "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                }
                // For arrays and hashes, the saved value is already the right type (RuntimeArray/RuntimeHash)

                if (varIndex != -1 && !loopVariableIsGlobal) {
                    // Local variable - restore it
                    mv.visitVarInsn(Opcodes.ASTORE, varIndex);
                    emitActiveLexicalBind(emitterVisitor, varIndex, varName, innerOp.tokenIndex);
                    if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 ref-alias: restored local var " + varName + " from index " + savedValueIndex);
                } else {
                    // Global variable - restore it
                    String globalName = globalVarName != null
                            ? globalVarName
                            : NameNormalizer.normalizeVariableName(
                                    ((IdentifierNode) innerOp.operand).name,
                                    emitterVisitor.ctx.symbolTable.getCurrentPackage());
                    mv.visitLdcInsn(globalName);
                    mv.visitInsn(Opcodes.SWAP);

                    if (innerOp.operator.equals("$")) {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "aliasGlobalVariable",
                                "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                                false);
                    } else if (innerOp.operator.equals("@")) {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "aliasGlobalArray",
                                "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;)V",
                                false);
                    } else if (innerOp.operator.equals("%")) {
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                                "aliasGlobalHash",
                                "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;)V",
                                false);
                    }

                    if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 ref-alias: restored global var " + globalName + " from index " + savedValueIndex);
                }
            }
        }

        // Emit control flow handler (if enabled)
        if (ENABLE_LOOP_HANDLERS) {
            // Get parent loop labels (if any)
            LoopLabels parentLoopLabels = emitterVisitor.ctx.javaClassInfo.getParentLoopLabels();

            // Get goto labels from current scope (TODO: implement getGotoLabels in EmitterContext)
            java.util.Map<String, org.objectweb.asm.Label> gotoLabels = null;  // For now

            // Check if this is the outermost loop in the main program
            boolean isMainProgramOutermostLoop = emitterVisitor.ctx.compilerOptions.isMainProgram
                    && parentLoopLabels == null;

            // Emit the handler
            emitControlFlowHandler(
                    mv,
                    currentLoopLabels,
                    parentLoopLabels,
                    emitterVisitor.ctx.javaClassInfo.returnLabel,
                    gotoLabels,
                    isMainProgramOutermostLoop);
        }

        // Restore dynamic variable stack for our localization
        if ((needLocalizeUnderscore || needLocalizeGlobalLoopVar) && dynamicIndex != -1) {
            mv.visitVarInsn(Opcodes.ALOAD,
                    emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
            mv.visitVarInsn(Opcodes.ILOAD, dynamicIndex);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DynamicVariableManager",
                    "popToLocalLevel",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;I)V",
                    false);
        }

        if (savedGlobalUnderscoreIndex != -1) {
            mv.visitLdcInsn(globalVarName);
            mv.visitVarInsn(Opcodes.ALOAD, savedGlobalUnderscoreIndex);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "restoreForeachGlobalVariable",
                    "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                    false);
        }

        Local.localTeardown(localRecord, mv,
                emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);

        EmitStatement.emitScopeExitNullStores(emitterVisitor.ctx, scopeIndex, true);
        if (foreachSourceOwnerDepth >= 0) {
            mv.visitVarInsn(Opcodes.ILOAD, foreachSourceOwnerDepth);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/MortalList",
                    "restoreForeachSourceOwnerDepth",
                    "(I)V",
                    false);
        }
        emitterVisitor.ctx.symbolTable.exitScope(scopeIndex);

        if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
            // Foreach loop returns empty string when it completes normally
            // This is different from an empty list in scalar context (which would be undef)
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR || emitterVisitor.ctx.contextType == RuntimeContextType.RUNTIME) {
                // Return empty string
                mv.visitFieldInsn(Opcodes.GETSTATIC, "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                        "scalarEmptyString", "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;");
            } else {
                // LIST context: Return empty list
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);
            }
        }

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("FOR1 end");
    }

    /**
     * Emits control flow handler for a foreach loop.
     * Handles marked RuntimeList objects (last/next/redo/goto) that propagate from nested calls.
     *
     * @param mv                         The MethodVisitor to emit bytecode to
     * @param loopLabels                 The loop labels (controlFlowHandler, next, redo, last)
     * @param parentLoopLabels           The parent loop's labels (null if this is the outermost loop)
     * @param returnLabel                The subroutine's return label
     * @param gotoLabels                 Map of goto label names to ASM Labels in current scope
     * @param isMainProgramOutermostLoop True if this is the outermost loop in main program (should throw error instead of returning)
     */
    private static void emitControlFlowHandler(
            MethodVisitor mv,
            LoopLabels loopLabels,
            LoopLabels parentLoopLabels,
            org.objectweb.asm.Label returnLabel,
            java.util.Map<String, org.objectweb.asm.Label> gotoLabels,
            boolean isMainProgramOutermostLoop) {

        if (!ENABLE_LOOP_HANDLERS) {
            return;  // Feature not enabled yet
        }

        if (DEBUG_LOOP_CONTROL_FLOW) {
            System.out.println("[DEBUG] Emitting control flow handler for loop: " + loopLabels.labelName);
        }

        // Handler label
        mv.visitLabel(loopLabels.controlFlowHandler);

        // Stack: [RuntimeControlFlowList] - guaranteed clean by call site or parent handler

        // Cast to RuntimeControlFlowList (we know it's marked)
        mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");

        // Get control flow type (enum)
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                "getControlFlowType",
                "()Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;",
                false);

        // Convert enum to ordinal for switch
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/ControlFlowType",
                "ordinal",
                "()I",
                false);

        // Tableswitch on control flow type
        Label handleLast = new Label();
        Label handleNext = new Label();
        Label handleRedo = new Label();
        Label handleGoto = new Label();
        Label propagateToParent = new Label();

        mv.visitTableSwitchInsn(
                0,  // min (LAST.ordinal())
                3,  // max (GOTO.ordinal())
                propagateToParent,  // default (TAILCALL or unknown)
                handleLast,   // 0: LAST
                handleNext,   // 1: NEXT
                handleRedo,   // 2: REDO
                handleGoto    // 3: GOTO
        );

        // Handle LAST
        mv.visitLabel(handleLast);
        emitLabelCheck(mv, loopLabels.labelName, loopLabels.lastLabel, propagateToParent);
        // emitLabelCheck never returns (either matches and jumps to target, or jumps to noMatch)

        // Handle NEXT
        mv.visitLabel(handleNext);
        emitLabelCheck(mv, loopLabels.labelName, loopLabels.nextLabel, propagateToParent);
        // emitLabelCheck never returns

        // Handle REDO
        mv.visitLabel(handleRedo);
        emitLabelCheck(mv, loopLabels.labelName, loopLabels.redoLabel, propagateToParent);
        // emitLabelCheck never returns

        // Handle GOTO
        mv.visitLabel(handleGoto);
        if (gotoLabels != null && !gotoLabels.isEmpty()) {
            // Check each goto label in current scope
            for (java.util.Map.Entry<String, org.objectweb.asm.Label> entry : gotoLabels.entrySet()) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                        "getControlFlowLabel",
                        "()Ljava/lang/String;",
                        false);
                mv.visitLdcInsn(entry.getKey());
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "java/lang/String",
                        "equals",
                        "(Ljava/lang/Object;)Z",
                        false);
                Label notThisGoto = new Label();
                mv.visitJumpInsn(Opcodes.IFEQ, notThisGoto);

                // Match! Pop marked RuntimeList and jump to goto label
                mv.visitInsn(Opcodes.POP);
                mv.visitJumpInsn(Opcodes.GOTO, entry.getValue());

                mv.visitLabel(notThisGoto);
            }
        }
        // Fall through to propagateToParent if no goto label matched

        // Propagate to parent handler or return
        mv.visitLabel(propagateToParent);
        if (parentLoopLabels != null && parentLoopLabels.controlFlowHandler != null) {
            // Chain to parent loop's handler
            mv.visitJumpInsn(Opcodes.GOTO, parentLoopLabels.controlFlowHandler);
        } else if (isMainProgramOutermostLoop) {
            // Outermost loop in main program - throw error immediately
            // Stack: [RuntimeControlFlowList]

            // Cast to RuntimeControlFlowList
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");

            // Get the marker field
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "marker",
                    "Lorg/perlonjava/runtime/runtimetypes/ControlFlowMarker;");

            // Call marker.throwError() - this method never returns
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/ControlFlowMarker",
                    "throwError",
                    "()V",
                    false);

            // Should never reach here (method throws), but add RETURN for verifier
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitInsn(Opcodes.ARETURN);
        } else {
            // Outermost loop in subroutine - return to caller (will be caught by Phase 4 or parent)
            mv.visitJumpInsn(Opcodes.GOTO, returnLabel);
        }
    }

    /**
     * Emits bytecode to check if a label matches the current loop, and jump if it does.
     * If the label is null (unlabeled) or matches, POPs the marked RuntimeList and jumps to target.
     * Otherwise, falls through to next handler.
     *
     * @param mv            The MethodVisitor
     * @param loopLabelName The name of the current loop (null if unlabeled)
     * @param targetLabel   The ASM Label to jump to if this label matches
     * @param noMatch       The label to jump to if the label doesn't match
     */
    private static void emitLabelCheck(
            MethodVisitor mv,
            String loopLabelName,
            Label targetLabel,
            Label noMatch) {

        // SIMPLIFIED PATTERN to avoid ASM frame computation issues:
        // Use a helper method that returns boolean instead of complex branching

        // Stack: [RuntimeControlFlowList]

        // Call helper method: RuntimeControlFlowList.matchesLabel(String loopLabel)
        // This returns true if the control flow label matches the loop label
        mv.visitInsn(Opcodes.DUP);  // Duplicate for use after check
        if (loopLabelName != null) {
            mv.visitLdcInsn(loopLabelName);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                "matchesLabel",
                "(Ljava/lang/String;)Z",
                false);

        // Stack: [RuntimeControlFlowList] [boolean]

        // If match, pop and jump to target
        mv.visitJumpInsn(Opcodes.IFEQ, noMatch);

        // Match! Pop RuntimeControlFlowList and jump to target
        mv.visitInsn(Opcodes.POP);
        mv.visitJumpInsn(Opcodes.GOTO, targetLabel);

        // No match label is handled by caller (falls through)
    }

    private static void emitFor1AsWhileLoop(EmitterVisitor emitterVisitor, For1Node node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        Label loopStart = new Label();
        Label loopEnd = new Label();

        // Obtain the iterator for the list
        node.list.accept(emitterVisitor.with(RuntimeContextType.LIST));
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase", "iterator", "()Ljava/util/Iterator;", false);

        int iteratorIndex = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        mv.visitVarInsn(Opcodes.ASTORE, iteratorIndex);

        mv.visitLabel(loopStart);

        // Check for pending signals (alarm, etc.) at loop entry
        EmitStatement.emitSignalCheck(mv);

        // Check if iterator has more elements
        mv.visitVarInsn(Opcodes.ALOAD, iteratorIndex);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        mv.visitJumpInsn(Opcodes.IFEQ, loopEnd);

        // Get next value
        mv.visitVarInsn(Opcodes.ALOAD, iteratorIndex);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");

        // Assign to variable $$f
        node.variable.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        // Stack: iteratorValue, dereferenced_var
        mv.visitInsn(Opcodes.SWAP);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                "set", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        mv.visitInsn(Opcodes.POP);

        Label redoLabel = new Label();
        mv.visitLabel(redoLabel);

        emitterVisitor.ctx.javaClassInfo.pushLoopLabels(
                node.labelName,
                new Label(),
                redoLabel,
                loopEnd,
                RuntimeContextType.VOID);
        LoopLabels loopLabels = emitterVisitor.ctx.javaClassInfo.getInnermostLoopLabels();
        loopLabels.dynamicLocalLevelSlot = Local.saveLocalLevel(emitterVisitor.ctx, mv);

        node.body.accept(emitterVisitor.with(RuntimeContextType.VOID));

        emitterVisitor.ctx.javaClassInfo.popLoopLabels();

        mv.visitJumpInsn(Opcodes.GOTO, loopStart);

        mv.visitLabel(loopEnd);

        if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
            // Foreach loop returns empty string when it completes normally
            // This is different from an empty list in scalar context (which would be undef)
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR || emitterVisitor.ctx.contextType == RuntimeContextType.RUNTIME) {
                // Return empty string
                mv.visitFieldInsn(Opcodes.GETSTATIC, "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                        "scalarEmptyString", "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;");
            } else {
                // LIST context: Return empty list
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);
            }
        }
    }

    /**
     * Emit bytecode to check RuntimeControlFlowRegistry and handle any registered control flow.
     * This is called after loop body execution to catch non-local control flow markers.
     *
     * @param mv         The MethodVisitor
     * @param loopLabels The current loop's labels
     * @param redoLabel  The redo target
     * @param nextLabel  The next/continue target
     * @param lastLabel  The last/exit target
     */
    private static void emitRegistryCheck(MethodVisitor mv, LoopLabels loopLabels,
                                          Label redoLabel, Label nextLabel, Label lastLabel) {
        // ULTRA-SIMPLE pattern to avoid ASM issues:
        // Call a single helper method that does ALL the checking and returns an action code

        String labelName = loopLabels.labelName;
        if (labelName != null) {
            mv.visitLdcInsn(labelName);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }

        // Call: int action = RuntimeControlFlowRegistry.checkLoopAndGetAction(String labelName)
        // Returns: 0=none, 1=last, 2=next, 3=redo
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowRegistry",
                "checkLoopAndGetAction",
                "(Ljava/lang/String;)I",
                false);

        // Use TABLESWITCH for clean bytecode.
        // IMPORTANT: action 0 means "no marker" and must *not* jump.
        Label noAction = new Label();
        mv.visitTableSwitchInsn(
                0,  // min (NONE)
                3,  // max (REDO)
                noAction,  // default
                noAction,  // 0: NONE
                lastLabel, // 1: LAST
                nextLabel, // 2: NEXT
                redoLabel  // 3: REDO
        );

        mv.visitLabel(noAction);
    }
}
