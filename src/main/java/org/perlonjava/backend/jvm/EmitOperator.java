package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.BooleanCallContext;
import org.perlonjava.frontend.analysis.ReturnTypeVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.operators.OperatorHandler;
import org.perlonjava.runtime.operators.ScalarGlobOperator;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.perlmodule.Version;

/**
 * The EmitOperator class is responsible for handling various operators
 * and generating the corresponding bytecode using ASM.
 */
public class EmitOperator {

    private static final boolean ENABLE_SPILL_BINARY_LHS = true;

    static String booleanConversionMethod(EmitterVisitor emitterVisitor, String defaultMethod) {
        boolean noOverloading = "getBoolean".equals(defaultMethod)
                && emitterVisitor.ctx.symbolTable != null
                && emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_NO_AMAGIC);
        if (noOverloading) {
            return "getBooleanNoOverload";
        }
        return defaultMethod;
    }

    static void emitOperator(Node node, EmitterVisitor emitterVisitor) {
        // Extract operator string from the node
        String operator = null;
        if (node instanceof OperatorNode operatorNode) {
            operator = operatorNode.operator;
        } else if (node instanceof BinaryOperatorNode binaryOperatorNode) {
            operator = binaryOperatorNode.operator;
        } else {
            throw new PerlCompilerException(node.getIndex(), "Node must be OperatorNode or BinaryOperatorNode", emitterVisitor.ctx.errorUtil);
        }

        // Check if `no overloading` is active - prefer NoOverload variant when available
        ScopedSymbolTable symbolTable = emitterVisitor.ctx.symbolTable;
        boolean noOverloading = symbolTable != null &&
                symbolTable.isStrictOptionEnabled(Strict.HINT_NO_AMAGIC);
        OperatorHandler operatorHandler = noOverloading ? OperatorHandler.getNoOverload(operator) : null;
        boolean warnUninit = emitterVisitor.ctx.symbolTable.isWarningCategoryEnabled("uninitialized")
                || emitterVisitor.ctx.compilerOptions.warnFlag;
        // Check if uninitialized warnings are enabled at compile time
        // Use warn variant for zero-overhead when warnings disabled
        if (operatorHandler == null) {
            operatorHandler = warnUninit
                    ? OperatorHandler.getWarn(operator)
                    : OperatorHandler.get(operator);
        }
        if (node instanceof BinaryOperatorNode binary
                && (operator.equals("===") || operator.equals("!=="))) {
            Object useInteger = binary.getAnnotation("useInteger");
            boolean integerComparison = useInteger instanceof Boolean value
                    ? value
                    : symbolTable != null && symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER);
            if (integerComparison) {
                operatorHandler = OperatorHandler.get(operator + "_integer");
            }
        }
        if (operatorHandler == null) {
            throw new PerlCompilerException(node.getIndex(), "Operator \"" + operator + "\" doesn't have a defined JVM descriptor", emitterVisitor.ctx.errorUtil);
        }
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("emitOperator " +
                operatorHandler.methodType() + " " +
                operatorHandler.className() + " " +
                operatorHandler.methodName() + " " +
                operatorHandler.descriptor()
        );
        if (operator.equals("==") && warnUninit && node instanceof BinaryOperatorNode binary) {
            var location = emitterVisitor.ctx.errorUtil.getSourceLocationAccurate(binary.getIndex());
            emitterVisitor.ctx.mv.visitLdcInsn(location.fileName());
            emitterVisitor.ctx.mv.visitLdcInsn(location.lineNumber());
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/CompareOperators",
                    "equalToWarnAt",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            emitterVisitor.ctx.mv.visitMethodInsn(
                operatorHandler.methodType(),
                operatorHandler.className(),
                operatorHandler.methodName(),
                operatorHandler.descriptor(),
                false
            );
        }

        // Handle non-local control-flow results before scalar/void context
        // conversion can treat them as ordinary empty lists. Map/grep can
        // return markers from their block, and unsupported fork uses this to
        // skip the active Test::More subtest.
        if (operator.equals("map") || operator.equals("grep") || operator.equals("fork")) {
            EmitSubroutine.emitTaggedControlFlowHandling(emitterVisitor);
        }

        // Handle context
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            handleVoidContext(emitterVisitor);
        } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
            handleScalarContext(emitterVisitor, node);
        }
    }

    static void emitOperatorWithKey(String operator, Node node, EmitterVisitor emitterVisitor) {
        boolean noOverloading = emitterVisitor.ctx.symbolTable != null
                && emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_NO_AMAGIC);
        OperatorHandler operatorHandler = noOverloading
                ? OperatorHandler.getNoOverload(operator) : null;
        // Check if uninitialized warnings are enabled at compile time
        // Use warn variant for zero-overhead when warnings disabled
        if (operatorHandler == null) {
            boolean warnUninit = emitterVisitor.ctx.symbolTable.isWarningCategoryEnabled("uninitialized");
            operatorHandler = warnUninit
                    ? OperatorHandler.getWarn(operator)
                    : OperatorHandler.get(operator);
        }
        if (operatorHandler == null) {
            throw new PerlCompilerException(node.getIndex(), "Operator \"" + operator + "\" doesn't have a defined JVM descriptor", emitterVisitor.ctx.errorUtil);
        }
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("emitOperator " +
                operatorHandler.methodType() + " " +
                operatorHandler.className() + " " +
                operatorHandler.methodName() + " " +
                operatorHandler.descriptor()
        );
        emitterVisitor.ctx.mv.visitMethodInsn(
                operatorHandler.methodType(),
                operatorHandler.className(),
                operatorHandler.methodName(),
                operatorHandler.descriptor(),
                false
        );

        // Handle context
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            handleVoidContext(emitterVisitor);
        } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
            handleScalarContext(emitterVisitor, node);
        }
    }

    /**
     * Handles the 'readdir' operator, which reads directory contents.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The operator node representing the 'readdir' operation.
     */
    static void handleReaddirOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Accept the operand in SCALAR context.
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        emitterVisitor.pushCallContext();
        emitOperator(node, emitterVisitor);
    }

    /**
     * Handles the 'keys' operator, which retrieves keys from a data structure.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The operator node representing the 'keys' operation.
     */
    static void handleOpWithList(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Accept the operand in LIST context.
        node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));

        if (node.operator.equals("keys")
                && (emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE
                || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE_LIST
                // The final expression in an :lvalue subroutine is normally
                // compiled in runtime context.  Preserve keys' assignable
                // proxy there too, so the return boundary can distinguish
                // scalar preallocation from forbidden list assignment.
                || emitterVisitor.ctx.javaClassInfo.isLvalueSubroutine)) {
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode", "keysLvalue",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            return;
        }

        // keys() depends on context (scalar/list/void), so pass call context.
        if (node.operator.equals("keys")) {
            emitterVisitor.pushCallContext();
        }

        emitOperator(node, emitterVisitor);
    }

    static void handleEach(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Accept the operand in LIST context.
        node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
        emitterVisitor.pushCallContext();
        emitOperator(node, emitterVisitor);
    }

    /**
     * Handles the 'readline' operator for reading lines from a file handle.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The binary operator node representing the 'readline' operation.
     */
    static void handleReadlineOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        String operator = node.operator;
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleReadlineOperator " + node);

        // Set the handle name for error messages (e.g., "$f", "STDIN")
        Object handleNameObj = node.getAnnotation("handleName");
        if (handleNameObj instanceof String handleName) {
            emitterVisitor.ctx.mv.visitLdcInsn(handleName);
        } else {
            emitterVisitor.ctx.mv.visitInsn(Opcodes.ACONST_NULL);
        }
        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeIO",
                "setLastReadlineHandleName", "(Ljava/lang/String;)V", false);

        // Emit the File Handle
        emitFileHandle(emitterVisitor.with(RuntimeContextType.SCALAR), node.left);

        if (operator.equals("readline")) {
            emitterVisitor.pushCallContext();
            if (Boolean.TRUE.equals(node.getAnnotation("implicitArgvReadline"))) {
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/DiamondIO",
                        "readline",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;I)"
                                + "Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                        false);
                if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                    handleVoidContext(emitterVisitor);
                } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                    handleScalarContext(emitterVisitor, node);
                }
                return;
            }
        }
        emitOperator(node, emitterVisitor);
    }

    static void handleBinmodeOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        // Emit the File Handle
        emitFileHandle(emitterVisitor.with(RuntimeContextType.SCALAR), node.left);

        int handleSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledHandle = handleSlot >= 0;
        if (!pooledHandle) {
            handleSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }
        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, handleSlot);

        // Accept the right operand in LIST context
        node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));

        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ALOAD, handleSlot);
        emitterVisitor.ctx.mv.visitInsn(Opcodes.SWAP);

        if (pooledHandle) {
            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
        }

        // Emit the operator
        emitOperator(node, emitterVisitor);
    }

    static void handleTruncateOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        // Emit the File Handle or file name
        if (node.left instanceof StringNode) {
            // If the left node is a filename, accept it in SCALAR context
            node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        } else {
            emitFileHandle(emitterVisitor.with(RuntimeContextType.SCALAR), node.left);
        }

        // Accept the right operand in LIST context
        node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));
        emitOperator(node, emitterVisitor);
    }

    // Handles the 'say' operator for outputting data.
    static void handleSayOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        String operator = node.operator;
        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Emit the argument list in LIST context.
        node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));

        // Spill the argument list to a local variable to avoid ASM frame issues
        // when the filehandle is a complex expression (e.g., function call)
        int argSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledArg = argSlot >= 0;
        if (!pooledArg) {
            argSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }
        mv.visitVarInsn(Opcodes.ASTORE, argSlot);

        // Emit the File Handle
        emitFileHandle(emitterVisitor.with(RuntimeContextType.SCALAR), node.left);

        // Reload the argument list and swap to get correct order for IOOperator.print
        mv.visitVarInsn(Opcodes.ALOAD, argSlot);
        mv.visitInsn(Opcodes.SWAP);

        if (pooledArg) {
            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
        }

        // Pass the source site to print so warnings raised inside the runtime
        // builtin retain their Perl location even when the generated frame is
        // hidden by tied-handle dispatch.
        if ("print".equals(operator)) {
            var location = emitterVisitor.ctx.errorUtil != null
                    ? emitterVisitor.ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex) : null;
            String fileName = location != null ? location.fileName()
                    : (emitterVisitor.ctx.compilerOptions.fileName != null
                            ? emitterVisitor.ctx.compilerOptions.fileName : "(eval)");
            int lineNumber = location != null ? location.lineNumber() : 0;
            emitterVisitor.ctx.mv.visitLdcInsn(fileName);
            emitterVisitor.ctx.mv.visitLdcInsn(lineNumber);
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/IOOperator", operator,
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                            + "Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/IOOperator", operator,
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        // If the context is VOID, pop the result from the stack.
        handleVoidContext(emitterVisitor);
    }

    // Handles the unary plus operator, which is a no-op in many contexts.
    static void handleUnaryPlusOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        node.operand.accept(emitterVisitor);
    }

    // Handles the 'index' built-in function, which finds the position of a substring.
    static void handleIndexBuiltin(EmitterVisitor emitterVisitor, OperatorNode node) {
        EmitterVisitor scalarVisitor = emitterVisitor.with(RuntimeContextType.SCALAR);
        if (node.operand instanceof ListNode operand) {
            if (!operand.elements.isEmpty()) {
                MethodVisitor mv = emitterVisitor.ctx.mv;

                int arg0Slot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArg0 = arg0Slot >= 0;
                if (!pooledArg0) {
                    arg0Slot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }

                int arg1Slot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArg1 = arg1Slot >= 0;
                if (!pooledArg1) {
                    arg1Slot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }

                int arg2Slot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArg2 = arg2Slot >= 0;
                if (!pooledArg2) {
                    arg2Slot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }

                operand.elements.get(0).accept(scalarVisitor);
                mv.visitVarInsn(Opcodes.ASTORE, arg0Slot);

                operand.elements.get(1).accept(scalarVisitor);
                mv.visitVarInsn(Opcodes.ASTORE, arg1Slot);

                if (operand.elements.size() == 3) {
                    operand.elements.get(2).accept(scalarVisitor);
                } else {
                    new OperatorNode("undef", null, node.tokenIndex).accept(scalarVisitor);
                }
                mv.visitVarInsn(Opcodes.ASTORE, arg2Slot);

                mv.visitVarInsn(Opcodes.ALOAD, arg0Slot);
                mv.visitVarInsn(Opcodes.ALOAD, arg1Slot);
                mv.visitVarInsn(Opcodes.ALOAD, arg2Slot);

                if (pooledArg2) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
                if (pooledArg1) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
                if (pooledArg0) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }

                emitOperator(node, emitterVisitor);
            }
        }
    }

    // Handles the 'atan2' function, which calculates the arctangent of two numbers.
    static void handleAtan2(EmitterVisitor emitterVisitor, OperatorNode node) {
        EmitterVisitor scalarVisitor = emitterVisitor.with(RuntimeContextType.SCALAR);
        if (node.operand instanceof ListNode operand) {
            operand.elements.get(0).accept(scalarVisitor);
            operand.elements.get(1).accept(scalarVisitor);
            emitOperator(node, emitterVisitor);
        }
    }

    // Handles the 'substr' built-in function with compile-time warning check.
    static void handleSubstrOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        EmitterVisitor scalarVisitor = emitterVisitor.with(RuntimeContextType.SCALAR);
        EmitterVisitor listVisitor = emitterVisitor.with(RuntimeContextType.LIST);
        if (node.operand instanceof ListNode operand) {
            // Create array for varargs operators
            MethodVisitor mv = emitterVisitor.ctx.mv;

            // Create array of RuntimeScalar with size equal to number of arguments
            mv.visitIntInsn(Opcodes.SIPUSH, operand.elements.size());
            mv.visitTypeInsn(Opcodes.ANEWARRAY, "org/perlonjava/runtime/runtimetypes/RuntimeBase");

            int argsArraySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledArgsArray = argsArraySlot >= 0;
            if (!pooledArgsArray) {
                argsArraySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, argsArraySlot);

            // Populate the array with arguments
            int index = 0;
            for (Node arg : operand.elements) {
                // Generate code for argument
                String argContext = (String) arg.getAnnotation("context");
                if (index == 0 && operand.elements.size() > 3) {
                    // Four-argument substr gives its first operand loose
                    // lvalue context (notably `substr delete $h{k}, ...`).
                    arg.accept(emitterVisitor.with(RuntimeContextType.LVALUE));
                } else if (argContext != null && argContext.equals("SCALAR")) {
                    arg.accept(scalarVisitor);
                } else {
                    arg.accept(listVisitor);
                }

                int argSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArg = argSlot >= 0;
                if (!pooledArg) {
                    argSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                mv.visitVarInsn(Opcodes.ASTORE, argSlot);

                mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
                mv.visitIntInsn(Opcodes.SIPUSH, index);
                mv.visitVarInsn(Opcodes.ALOAD, argSlot);
                mv.visitInsn(Opcodes.AASTORE); // Store in array

                if (pooledArg) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
                index++;
            }

            String openTargetName = node.operator.equals("open") && !operand.elements.isEmpty()
                    ? openTargetName(operand.elements.getFirst()) : null;
            if (openTargetName != null) {
                mv.visitLdcInsn(openTargetName);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeIO",
                        "setLastReadlineHandleName", "(Ljava/lang/String;)V", false);
            }

            emitterVisitor.pushCallContext();
            mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);

            // Check if warnings are enabled at compile time
            ScopedSymbolTable symbolTable = emitterVisitor.ctx.symbolTable;
            boolean warnSubstr = symbolTable != null && symbolTable.isWarningCategoryEnabled("substr");

            // Call the appropriate method based on warning state
            String methodName = warnSubstr ? "substr" : "substrNoWarn";
            mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/Operator",
                    methodName,
                    "(I[Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);

            // Handle context
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }

            if (pooledArgsArray) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        }
    }

    private static String openTargetName(Node node) {
        if (node instanceof OperatorNode wrapper && wrapper.operator.equals("scalar")) {
            node = wrapper.operand;
        }
        if (node instanceof BinaryOperatorNode element
                && (element.operator.equals("[") || element.operator.equals("{"))
                && element.left instanceof OperatorNode scalar
                && scalar.operator.equals("$")
                && scalar.operand instanceof IdentifierNode identifier) {
            return "$" + identifier.name + (element.operator.equals("[") ? "[...]" : "{...}");
        }
        if (node instanceof OperatorNode scalar && scalar.operator.equals("$")
                && scalar.operand instanceof IdentifierNode identifier) {
            return "$" + identifier.name;
        }
        return null;
    }

    // Handle an operator that was parsed using a Perl prototype.
    static void handleOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        if ((node.operator.equals("keys") || node.operator.equals("values") || node.operator.equals("each"))
                && isKeyValueSlice(node.operand)) {
            throw new PerlCompilerException(node.tokenIndex,
                    "Experimental " + node.operator + " on scalar is now forbidden",
                    emitterVisitor.ctx.errorUtil);
        }
        EmitterVisitor scalarVisitor = emitterVisitor.with(RuntimeContextType.SCALAR);
        EmitterVisitor listVisitor = emitterVisitor.with(RuntimeContextType.LIST);
        if (node.operand instanceof ListNode operand) {
            // Create array for varargs operators
            MethodVisitor mv = emitterVisitor.ctx.mv;

            // Create array of RuntimeScalar with size equal to number of arguments
            mv.visitIntInsn(Opcodes.SIPUSH, operand.elements.size());
            mv.visitTypeInsn(Opcodes.ANEWARRAY, "org/perlonjava/runtime/runtimetypes/RuntimeBase");

            int argsArraySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooledArgsArray = argsArraySlot >= 0;
            if (!pooledArgsArray) {
                argsArraySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, argsArraySlot);

            // Populate the array with arguments
            int index = 0;
            for (Node arg : operand.elements) {
                // Generate code for argument
                String argContext = (String) arg.getAnnotation("context");
                if (argContext != null && argContext.equals("SCALAR")) {
                    arg.accept(scalarVisitor);
                } else {
                    arg.accept(listVisitor);
                }

                int argSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArg = argSlot >= 0;
                if (!pooledArg) {
                    argSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }
                mv.visitVarInsn(Opcodes.ASTORE, argSlot);

                mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
                mv.visitIntInsn(Opcodes.SIPUSH, index);
                mv.visitVarInsn(Opcodes.ALOAD, argSlot);
                mv.visitInsn(Opcodes.AASTORE); // Store in array

                if (pooledArg) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
                index++;
            }

            emitterVisitor.pushCallContext();
            mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);

            emitOperator(node, emitterVisitor);

            if (pooledArgsArray) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        }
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

    // Handles the 'die' built-in function, which throws an exception.
    static void handleDieBuiltin(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Handle:  die LIST
        //   static RuntimeBase die(RuntimeBase value, int ctx)
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleDieBuiltin " + node);
        MethodVisitor mv = emitterVisitor.ctx.mv;
        // Accept the operand in LIST context.
        node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));

        // Push the formatted line number as a message using getSourceLocationAccurate to honor #line directives.
        // warn/die report the enclosing statement's COP line, exactly like caller,
        // so "$ok\n  or warn ..." blames the line the statement started on.
        int statementTokenIndex = emitterVisitor.ctx.javaClassInfo.statementTokenIndex;
        int locationTokenIndex = statementTokenIndex > 0 ? statementTokenIndex : node.tokenIndex;
        var loc = emitterVisitor.ctx.errorUtil.getSourceLocationAccurate(locationTokenIndex);
        String fileName = loc.fileName();
        int lineNumber = loc.lineNumber();
        Node message = new StringNode(" at " + fileName + " line " + lineNumber, node.tokenIndex);
        message.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        mv.visitLdcInsn(fileName);
        mv.visitLdcInsn(lineNumber);

        emitOperator(node, emitterVisitor);
    }

    // Handles the 'system' and 'exec' built-in functions.
    static void handleSystemBuiltin(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Handle:  reverse LIST
        //   static RuntimeBase reverse(RuntimeBase value, int ctx)
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleSystemBuiltin " + node);

        // Defensive: ensure operand is a ListNode
        ListNode operand;
        if (node.operand instanceof ListNode) {
            operand = (ListNode) node.operand;
        } else {
            operand = ListNode.makeList(node.operand);
        }
        boolean hasHandle = false;
        if (operand.handle != null) {
            //  `system {handle} LIST`
            hasHandle = true;
            operand.elements.addFirst(operand.handle);
        }

        try {
            // Accept the operand in LIST context.
            operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
        } finally {
            if (hasHandle) {
                operand.elements.removeFirst();
            }
        }

        // Push the boolean value of hasHandle to the stack
        MethodVisitor mv = emitterVisitor.ctx.mv;
        mv.visitInsn(hasHandle ? Opcodes.ICONST_1 : Opcodes.ICONST_0);

        emitterVisitor.pushCallContext();
        emitOperator(node, emitterVisitor);
    }

    // Handles the 'splice' built-in function, which modifies an array.
    static void handleSpliceBuiltin(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Handle:  splice @array, LIST
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleSpliceBuiltin " + node);
        Node args = node.operand;
        if (args instanceof ListNode listArgs) {
            if (!listArgs.elements.isEmpty()) {
                // Remove the first element from the list and accept it in LIST context.
                // Restore the list afterwards to avoid mutating the AST.
                Node first;
                try {
                    first = listArgs.elements.removeFirst();
                } catch (java.util.NoSuchElementException e) {
                    // Defensive: treat as no args.
                    first = null;
                }

                if (first != null) {
                    try {
                        MethodVisitor mv = emitterVisitor.ctx.mv;
                        first.accept(emitterVisitor.with(RuntimeContextType.LIST));

                        // Spill the first operand before evaluating remaining args so
                        // non-local control flow can't jump to returnLabel with an
                        // extra value on the JVM operand stack.
                        int firstSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                        boolean pooled = firstSlot >= 0;
                        if (!pooled) {
                            firstSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                        }
                        mv.visitVarInsn(Opcodes.ASTORE, firstSlot);

                        // Accept the remaining arguments in LIST context.
                        args.accept(emitterVisitor.with(RuntimeContextType.LIST));

                        mv.visitVarInsn(Opcodes.ALOAD, firstSlot);
                        mv.visitInsn(Opcodes.SWAP);

                        if (pooled) {
                            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                        }
                    } finally {
                        listArgs.elements.addFirst(first);
                    }
                } else {
                    // Accept all arguments in LIST context.
                    args.accept(emitterVisitor.with(RuntimeContextType.LIST));
                }
            } else {
                // Accept all arguments in LIST context.
                args.accept(emitterVisitor.with(RuntimeContextType.LIST));
            }
        } else {
            // Accept all arguments in LIST context.
            args.accept(emitterVisitor.with(RuntimeContextType.LIST));
        }
        emitOperator(node, emitterVisitor);
    }

    // Handles the 'push' operator, which adds elements to an array.
    static void handlePushOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        // Spill the left operand before evaluating the right side so non-local control flow
        // propagation can't jump to returnLabel with an extra value on the JVM operand stack.
        if (ENABLE_SPILL_BINARY_LHS) {
            MethodVisitor mv = emitterVisitor.ctx.mv;
            node.left.accept(emitterVisitor.with(RuntimeContextType.LIST));

            int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooled = leftSlot >= 0;
            if (!pooled) {
                leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

            node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));

            mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
            mv.visitInsn(Opcodes.SWAP);

            if (pooled) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        } else {
            // Accept both left and right operands in LIST context.
            node.left.accept(emitterVisitor.with(RuntimeContextType.LIST));
            node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));
        }
        emitOperator(node, emitterVisitor);
    }

    // Handles the 'map' operator, which applies a function to each element of a list.
    // Also handles grep, all, any, and sort operators.
    static void handleMapOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        String operator = node.operator;

        // Accept the right operand in LIST context and the left operand in SCALAR context.
        node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));  // list
        node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR)); // subroutine
        if (operator.equals("sort") &&
                emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
            // Both operands have been evaluated and are now on the stack.
            // Perl returns undef here without invoking the comparator.
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "fetchReferencedTiedScalarOnce",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                    false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "fetchTiedScalarsReferencedBySort",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            mv.visitInsn(Opcodes.POP); // input list
            mv.visitFieldInsn(Opcodes.GETSTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                    "scalarUndef",
                    "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;");
            return;
        }
        if (operator.equals("sort")) {
            // Push outer @_ so sort blocks can access $_[0], $_[1], etc.
            // (real Perl's sort BLOCK shares the surrounding sub's @_).
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            EmitVariable.materializeArguments(mv);
            emitterVisitor.pushCurrentPackage();
            emitterVisitor.pushCallContext();
        } else {
            // For map, grep, all, any: push the outer @_ so blocks can access $_[0], $_[1] etc.
            // @_ is at local variable slot 1 in subroutines
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            EmitVariable.materializeArguments(mv);
            emitterVisitor.pushCallContext();
        }
        emitOperator(node, emitterVisitor);
    }

    // Handles the 'diamond' operator, which reads input from a file or standard input.
    static void handleDiamondBuiltin(EmitterVisitor emitterVisitor, OperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        // Determine whether this is readline (<> or <<>>) or glob (<*.t>, <$var/*.t>).
        // After interpolation, glob patterns may produce non-StringNode operands
        // (e.g., BinaryOperatorNode for concatenation like $var . "/*.t").
        boolean isReadline = false;
        if (node.operand instanceof ListNode listNode) {
            if (listNode.elements.isEmpty()) {
                isReadline = true;
            } else if (listNode.elements.getFirst() instanceof StringNode stringNode) {
                isReadline = stringNode.value.isEmpty() || stringNode.value.equals("<>");
            }
            // If element is not a StringNode, it's an interpolated glob pattern → NOT readline
        }
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit diamond isReadline=" + isReadline);
        if (isReadline) {
            // Handle null filehandle:  <>  <<>>
            node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            emitterVisitor.pushCallContext();
            mv.visitInsn(Boolean.TRUE.equals(node.getAnnotation("doubleDiamond"))
                    ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            // Invoke the static method for reading lines.
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/DiamondIO",
                    "readline",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;IZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;", false);

            // Handle context
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }
        } else {
            // Handle globbing if the argument is not empty or "<>".
            // Do not mutate the original AST: create a local copy with operator rewritten.
            OperatorNode globNode = new OperatorNode("glob", node.operand, node.tokenIndex);
            globNode.id = node.id;
            globNode.annotations = node.annotations;
            handleGlobBuiltin(emitterVisitor, globNode);
        }
    }

    // Handles the 'chomp' built-in function, which removes trailing newlines from strings.
    static void handleChompBuiltin(EmitterVisitor emitterVisitor, OperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        // Accept the operand in LIST context.
        node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
        // Invoke the interface method for the operator.
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                node.operator,
                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        // If the context is VOID, pop the result from the stack.
        handleVoidContext(emitterVisitor);
    }

    // Handles the 'glob' built-in function, which performs filename expansion.
    static void handleGlobBuiltin(EmitterVisitor emitterVisitor, OperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Generate unique IDs for this glob instance
        int globId = ScalarGlobOperator.allocateId();

        int globIdSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        mv.visitLdcInsn(globId);
        mv.visitVarInsn(Opcodes.ISTORE, globIdSlot);

        // Accept the operand in SCALAR context.
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        int patternSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        mv.visitVarInsn(Opcodes.ASTORE, patternSlot);

        // public static RuntimeBase evaluate(id, patternArg, ctx)
        mv.visitVarInsn(Opcodes.ILOAD, globIdSlot);
        mv.visitVarInsn(Opcodes.ALOAD, patternSlot);
        emitterVisitor.pushCallContext();
        emitOperator(node, emitterVisitor);
    }

    // Handles the 'range' operator, which creates a range of values.
    // The operator is always emitted as ".." — in list context both `..` and
    // `...` act as the range operator; only the scalar-context flip-flop path
    // (handled elsewhere) cares about the distinction.
    static void handleRangeOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        // Accept both left and right operands in SCALAR context.
        node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        node.right.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        emitOperatorWithKey("..", node, emitterVisitor);
    }

    // Handles the 'substr' operator, which extracts a substring from a string.
    // Also handles 'join' and 'sprintf' which share similar argument handling.
    static void handleSubstr(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        // Accept the left operand in SCALAR context and the right operand in LIST context.
        // Spill the left operand before evaluating the right side so non-local control flow
        // propagation can't jump to returnLabel with an extra value on the JVM operand stack.
        boolean isBytes = emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES);
        if (ENABLE_SPILL_BINARY_LHS) {
            MethodVisitor mv = emitterVisitor.ctx.mv;
            node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

            int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooled = leftSlot >= 0;
            if (!pooled) {
                leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

            node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));

            mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
            mv.visitInsn(Opcodes.SWAP);

            if (pooled) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        } else {
            node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            node.right.accept(emitterVisitor.with(RuntimeContextType.LIST));
        }

        if (node.operator.equals("sprintf") && isBytes) {
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/SprintfOperator",
                    "sprintfBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);

            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }
            return;
        }

        // For substr, check if warnings are enabled at compile time
        if (node.operator.equals("substr")) {
            ScopedSymbolTable symbolTable = emitterVisitor.ctx.symbolTable;
            boolean warnSubstr = symbolTable != null && symbolTable.isWarningCategoryEnabled("substr");
            
            // Push context argument
            emitterVisitor.pushCallContext();
            
            // Call the appropriate method based on warning state
            String methodName = warnSubstr ? "substr" : "substrNoWarn";
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/Operator",
                    methodName,
                    "(I[Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);

            // Handle context
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }
            return;
        }

        // For join, check if `no overloading` is active and use joinNoOverload variant
        if (node.operator.equals("join") || node.operator.equals("join_interpolation")) {
            ScopedSymbolTable symbolTable = emitterVisitor.ctx.symbolTable;
            boolean noOverloading = symbolTable != null &&
                    symbolTable.isStrictOptionEnabled(Strict.HINT_NO_AMAGIC);
            if (noOverloading) {
                OperatorHandler operatorHandler = OperatorHandler.get("joinNoOverload");
                emitterVisitor.ctx.mv.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        operatorHandler.className(),
                        operatorHandler.methodName(),
                        operatorHandler.descriptor(),
                        false);

                if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                    handleVoidContext(emitterVisitor);
                } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                    handleScalarContext(emitterVisitor, node);
                }
                return;
            }
        }

        if (node.operator.equals("join_interpolation")) {
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "joinForInterpolation",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }
            return;
        }

        emitOperator(node, emitterVisitor);
    }

    // Handles the 'split' operator
    static void handleSplit(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        if (emitterVisitor.ctx.symbolTable != null
                && emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_RE_DEBUG)) {
            String extflags = splitDebugExtflags(node);
            if (extflags != null) System.err.println("r->extflags: " + extflags);
        }
        // Accept the left operand in SCALAR context and the right operand in LIST context.
        // IMPORTANT: split's EXPR argument (the string to split) must be evaluated in
        // SCALAR context per Perl semantics. This matters for functions like `reverse`
        // which behave differently in list vs scalar context.
        // Spill the left operand before evaluating the right side so non-local control flow
        // propagation can't jump to returnLabel with an extra value on the JVM operand stack.
        if (ENABLE_SPILL_BINARY_LHS) {
            MethodVisitor mv = emitterVisitor.ctx.mv;
            node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

            int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooled = leftSlot >= 0;
            if (!pooled) {
                leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

            // Evaluate the right side (EXPR [, LIMIT]) - each argument in SCALAR context
            // but produce a RuntimeList for the split runtime method.
            // We use SCALAR context here because split's EXPR must be in scalar context
            // (e.g., `reverse $str` should reverse the string, not reverse a list).
            emitSplitArgs(emitterVisitor, splitArgsWithAssignmentLimit(emitterVisitor, node.right));

            mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
            mv.visitInsn(Opcodes.SWAP);

            if (pooled) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        } else {
            node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            emitSplitArgs(emitterVisitor, splitArgsWithAssignmentLimit(emitterVisitor, node.right));
        }
        emitterVisitor.pushCallContext();
        boolean unicodeStrings = emitterVisitor.ctx.symbolTable != null
                && emitterVisitor.ctx.symbolTable.isFeatureCategoryEnabled("unicode_strings");
        emitterVisitor.ctx.mv.visitInsn(unicodeStrings ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        boolean bytesMode = emitterVisitor.ctx.symbolTable != null
                && emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES);
        emitterVisitor.ctx.mv.visitInsn(bytesMode ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        emitterVisitor.ctx.mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/operators/Operator",
                "split",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeList;IZZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                false);

        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            handleVoidContext(emitterVisitor);
        } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
            handleScalarContext(emitterVisitor, node);
        }
    }

    private static Node splitArgsWithAssignmentLimit(EmitterVisitor visitor, Node args) {
        int limit = visitor.ctx.splitAssignmentLimit;
        if (limit <= 0 || !(args instanceof ListNode list) || list.elements.size() != 1) return args;
        java.util.List<Node> elements = new java.util.ArrayList<>(list.elements);
        elements.add(new NumberNode("-1", list.tokenIndex));
        return new ListNode(elements, list.tokenIndex);
    }

    private static String splitDebugExtflags(BinaryOperatorNode node) {
        if (node.left == null || node.left instanceof StringNode
                || node.left instanceof BinaryOperatorNode binary && binary.operator.equals(".")) {
            return "SKIPWHITE WHITE";
        }
        if (!(node.left instanceof OperatorNode regex) || !regex.operator.equals("quoteRegex")
                || !(regex.operand instanceof ListNode operands) || operands.elements.isEmpty()) {
            return null;
        }
        if (operands.elements.get(0) instanceof StringNode pattern) {
            return switch (pattern.value) {
                case "\\s+" -> "WHITE";
                case "^" -> "START_ONLY";
                default -> "NULL";
            };
        }
        // Explicit qr// and interpolated regex syntax are never the implicit
        // split(" ") optimization, even when they evaluate to one space.
        return "NULL";
    }

    /**
     * Emits split's argument list, evaluating each element in SCALAR context
     * but producing a RuntimeList result. This ensures that expressions like
     * `reverse $str` are evaluated in scalar context (string reverse) not
     * list context (list reverse).
     */
    private static void emitSplitArgs(EmitterVisitor emitterVisitor, Node argsNode) {
        if (argsNode instanceof ListNode listNode && !listNode.elements.isEmpty()) {
            EmitterVisitor scalarVisitor = emitterVisitor.with(RuntimeContextType.SCALAR);
            MethodVisitor mv = emitterVisitor.ctx.mv;

            // Create a new RuntimeList and store in a spill slot
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);

            JavaClassInfo.SpillRef listRef = emitterVisitor.ctx.javaClassInfo.acquireSpillRefOrAllocate(emitterVisitor.ctx.symbolTable);
            emitterVisitor.ctx.javaClassInfo.storeSpillRef(mv, listRef);

            // Add each argument evaluated in SCALAR context
            for (Node element : listNode.elements) {
                element.accept(scalarVisitor);
                JavaClassInfo.SpillRef elemRef = emitterVisitor.ctx.javaClassInfo.acquireSpillRefOrAllocate(emitterVisitor.ctx.symbolTable);
                emitterVisitor.ctx.javaClassInfo.storeSpillRef(mv, elemRef);

                emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, listRef);
                emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, elemRef);
                emitterVisitor.ctx.javaClassInfo.releaseSpillRef(elemRef);

                // RuntimeList.add(RuntimeBase)
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList", "add",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V",
                        false);
            }

            // Load the completed list onto the stack
            emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, listRef);
            emitterVisitor.ctx.javaClassInfo.releaseSpillRef(listRef);
        } else {
            // Fallback: evaluate as LIST (no elements or not a ListNode)
            argsNode.accept(emitterVisitor.with(RuntimeContextType.LIST));
        }
    }

    // Handles the 'repeat' operator, which repeats a string or list a specified number of times.
    static void handleRepeat(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        // Spill the left operand before evaluating the right side so non-local control flow
        // propagation can't jump to returnLabel with an extra value on the JVM operand stack.
        if (ENABLE_SPILL_BINARY_LHS) {
            int leftCtx;
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                leftCtx = RuntimeContextType.SCALAR;
            } else if (node.left instanceof ListNode
                    && emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                leftCtx = RuntimeContextType.LIST;
            } else {
                leftCtx = RuntimeContextType.SCALAR;
            }
            node.left.accept(emitterVisitor.with(leftCtx));

            int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooled = leftSlot >= 0;
            if (!pooled) {
                leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, leftSlot);

            node.right.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

            mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
            mv.visitInsn(Opcodes.SWAP);

            if (pooled) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        } else {
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            } else if (node.left instanceof ListNode
                    && emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                node.left.accept(emitterVisitor.with(RuntimeContextType.LIST));
            } else {
                node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            }
            node.right.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        }
        emitterVisitor.pushCallContext();
        // Invoke the static method for the 'repeat' operator.
        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/operators/Operator",
                "repeat",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;", false);

        if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
            emitterVisitor.ctx.mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
        }

        // If the context is VOID, pop the result from the stack.
        handleVoidContext(emitterVisitor);
    }

    // Handles the 'concat' operator, which concatenates two strings.
    static void handleConcatOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        EmitterVisitor scalarVisitor =
                emitterVisitor.with(RuntimeContextType.SCALAR); // execute operands in scalar context
        // Accept both left and right operands in SCALAR context.
        if (ENABLE_SPILL_BINARY_LHS) {
            MethodVisitor mv = emitterVisitor.ctx.mv;
            node.left.accept(scalarVisitor); // target - left parameter
            int leftSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
            boolean pooled = leftSlot >= 0;
            if (!pooled) {
                leftSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
            }
            mv.visitVarInsn(Opcodes.ASTORE, leftSlot);
            node.right.accept(scalarVisitor); // right parameter
            mv.visitVarInsn(Opcodes.ALOAD, leftSlot);
            mv.visitInsn(Opcodes.SWAP);
            if (pooled) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }
        } else {
            node.left.accept(scalarVisitor); // target - left parameter
            node.right.accept(scalarVisitor); // right parameter
        }

        ScopedSymbolTable symbolTable = emitterVisitor.ctx.symbolTable;

        // Check if `no overloading` is active - use stringConcatNoOverload variant
        boolean noOverloading = symbolTable != null &&
                symbolTable.isStrictOptionEnabled(Strict.HINT_NO_AMAGIC);
        if (noOverloading) {
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "stringConcatNoOverload",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);

            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            }
            return;
        }

        boolean warnUninitialized = symbolTable != null && symbolTable.isWarningCategoryEnabled("uninitialized");
        if (warnUninitialized) {
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "stringConcatWarnUninitialized",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);

            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            }
            return;
        }

        emitOperator(node, emitterVisitor);
    }

    // Handles the 'scalar' operator, which forces a list into scalar context.
    static void handleScalar(EmitterVisitor emitterVisitor, OperatorNode node) {
        if (node.operand instanceof OperatorNode operatorNode && operatorNode.operator.equals("%")) {
            // `scalar %a` needs an explicit call because tied hashes have a SCALAR method
            node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            emitOperator(node, emitterVisitor); // This already calls handleVoidContext
            return;
        }

        // `scalar` preserves lvalueness when its caller requests it; the
        // prototype wrapper around four-argument substr's first argument
        // depends on this for loose lvalues such as delete($hash{key}).
        int operandContext = emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE
                ? RuntimeContextType.LVALUE : RuntimeContextType.SCALAR;
        node.operand.accept(emitterVisitor.with(operandContext));

        // Handle VOID context - pop the result if not needed
        handleVoidContext(emitterVisitor);
    }

    static void handleVoidContext(EmitterVisitor emitterVisitor) {
        // If the context is VOID, pop the result from the stack.
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
        }
    }

    /**
     * Handles void context for hash/array element access, forcing evaluation of tied variables.
     * <p>
     * For tied hashes/arrays, accessing an element returns a lazy proxy that only calls FETCH
     * when the value is actually used. In void context, we need to force the FETCH to happen
     * because tied variable access may have side effects (logging, caching, exceptions, etc.).
     * <p>
     * This is different from plain variable access ($x, @a, %h) which can be optimized out
     * because they don't have subscript expressions that might have side effects.
     *
     * @param emitterVisitor The visitor for emitting bytecode
     * @see <a href="https://github.com/fglock/PerlOnJava/issues/20">GitHub Issue #20</a>
     */
    static void handleVoidContextForTied(EmitterVisitor emitterVisitor) {
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            // Force evaluation of tied scalars by calling getBoolean(), which triggers FETCH
            // for TIED_SCALAR types. Then discard the boolean result.
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "getBoolean", "()Z", false);
            emitterVisitor.ctx.mv.visitInsn(Opcodes.POP);
        }
    }

    /**
     * Ensures the value on the stack is converted to RuntimeScalar if needed,
     * based on the node's return type.
     *
     * @param emitterVisitor The visitor for emitting bytecode
     * @param node           The node that produced the value on the stack
     */
    public static void handleScalarContext(EmitterVisitor emitterVisitor, Node node) {
        if (emitterVisitor.ctx.contextType != RuntimeContextType.SCALAR) {
            return; // Not in scalar context, nothing to do
        }

        String rawType = ReturnTypeVisitor.getReturnType(node);
        if (RuntimeDescriptorConstants.SCALAR_TYPE.equals(rawType)) {
            return; // Already a scalar
        }

        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Convert to scalar based on return type
        if (RuntimeDescriptorConstants.isKnownRuntimeType(rawType)) {
            // Extract the internal class name from the type descriptor
            String className = RuntimeDescriptorConstants.descriptorToInternalName(rawType);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, className,
                    "scalar", "()" + RuntimeDescriptorConstants.SCALAR_TYPE, false);
        } else {
            // For unknown types
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase", "scalar", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        }
    }

    // Handles the 'package' operator, which sets the current package for the symbol table.
    static void handlePackageOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Extract the package name from the operand.
        String name = ((IdentifierNode) node.operand).name;

        // Check if there's a version associated with this package and set it at compile time
        String version = emitterVisitor.ctx.symbolTable.getPackageVersion(name);
        if (version != null) {
            // Set $PackageName::VERSION at compile time using GlobalVariable
            String versionVarName = name + "::VERSION";
            GlobalVariable.getGlobalVariable(versionVarName)
                    .set(Version.packageDeclarationVersion(version));
        }

        // Set the current package in the symbol table.
        emitterVisitor.ctx.symbolTable.setCurrentPackage(name, node.getBooleanAnnotation("isClass"));
        // Also update the runtime current-package tracker so tools like
        // `require FILE` (which inspects InterpreterState.currentPackage to
        // compile the required file in the correct namespace) see the right
        // package after a `package Foo;` declaration in JVM-compiled code.
        //
        // Use the *scoped* (local) variant so the runtime tracker is restored
        // when the enclosing block / sub / file exits. Perl 5's `package Foo;`
        // is lexically scoped; without the restore, a `package DB;` inside
        // e.g. Carp::caller_info's inner `{ package DB; ... }` block would
        // leak past the block and break subsequent `do FILE` calls which
        // compile the loaded file in the *current* runtime package.
        emitterVisitor.ctx.mv.visitLdcInsn(name);
        emitterVisitor.ctx.mv.visitMethodInsn(
                org.objectweb.asm.Opcodes.INVOKESTATIC,
                "org/perlonjava/backend/bytecode/InterpreterState",
                "setCurrentPackageLocal",
                "(Ljava/lang/String;)V",
                false);
        // Set debug information for the file name.
        ByteCodeSourceMapper.setDebugInfoFileName(emitterVisitor.ctx);
        if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
            // If context is not void, return an empty list.
            ListNode listNode = new ListNode(node.tokenIndex);
            listNode.accept(emitterVisitor);
        }
    }

    public static void emitFileHandle(EmitterVisitor emitterVisitor, Node node) {
        EmitterContext ctx = emitterVisitor.ctx;

        // Emit the File Handle or file name
        if (node instanceof IdentifierNode) {
            // `print FILE 123`
            // retrieve STDOUT, STDERR from GlobalIORef
            // fetch a global fileHandle by name

            // resolve the full name of the file handle
            String name = ((IdentifierNode) node).name;
            name = NameNormalizer.normalizeVariableName(name, ctx.symbolTable.getCurrentPackage());

            ctx.mv.visitLdcInsn(name);
            ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "getGlobalIO",
                    "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeGlob;",
                    false);
        } else {
            node.accept(emitterVisitor);
        }
    }

    static void handleTimeOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        emitOperator(node, emitterVisitor);
    }

    static void handleWantArrayOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ILOAD,
                emitterVisitor.ctx.symbolTable.getVariableIndex("wantarray"));
        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "resolveWantArrayContext", "(I)I", false);
        emitOperator(node, emitterVisitor);
    }

    static void handleGetppidOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        emitterVisitor.pushCallContext();
        emitOperator(node, emitterVisitor);
    }

    static void handleUndefOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        if (node.operand == null) {
            if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                emitUndef(emitterVisitor.ctx.mv);
            }
            return;
        }

        // Special handling for `undef &$coderef` and `undef &{EXPR}`. The
        // normal path would call the subroutine and undefine its return value,
        // but Perl undefines the CV in place so saved coderefs observe a later
        // redefinition.
        if (node.operand instanceof ListNode listNode && listNode.elements.size() == 1) {
            Node element = listNode.elements.getFirst();
            if (element instanceof OperatorNode ampNode && ampNode.operator.equals("&")) {
                Node codeRefExpression = null;
                boolean dereferenceDynamicCodeRef = false;
                if (ampNode.operand instanceof OperatorNode dollarNode && dollarNode.operator.equals("$")) {
                    codeRefExpression = dollarNode;
                } else if (!(ampNode.operand instanceof IdentifierNode)) {
                    codeRefExpression = ampNode.operand;
                    dereferenceDynamicCodeRef = true;
                }
                if (codeRefExpression != null) {
                    codeRefExpression.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                    boolean assignmentReturnsCodeRef = codeRefExpression instanceof BinaryOperatorNode assignment
                            && assignment.operator.equals("=")
                            && assignment.right instanceof SubroutineNode;
                    if (dereferenceDynamicCodeRef && !assignmentReturnsCodeRef) {
                        emitterVisitor.pushCurrentPackage();
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                "codeDerefNonStrict",
                                "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    }
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "undefineCodeReference",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                    handleVoidContext(emitterVisitor);
                    return;
                }
                if (ampNode.operand instanceof IdentifierNode identifierNode) {
                    String name = NameNormalizer.normalizeVariableName(
                            identifierNode.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
                    MethodVisitor mv = emitterVisitor.ctx.mv;
                    mv.visitLdcInsn(name);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "undefineVisibleGlobalCodeRef",
                            "(Ljava/lang/String;)V",
                            false);
                    if (emitterVisitor.ctx.contextType != RuntimeContextType.VOID) {
                        emitUndef(mv);
                    }
                    return;
                }
            }
        }

        Node undefTarget = singleUndefOperand(node.operand);
        if (isScalarUndefTarget(undefTarget)) {
            emitScalarUndefAssignment(emitterVisitor, undefTarget);
            MethodVisitor mv = emitterVisitor.ctx.mv;
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                mv.visitInsn(Opcodes.POP);
            } else {
                mv.visitInsn(Opcodes.POP);
                emitUndef(mv);
            }
            return;
        }

        // Use LIST context to avoid runtime context conversion that would convert
        // hashes/arrays to scalars when the containing subroutine is called in scalar context.
        // The undef operator needs the actual container to call undefine() on it.
        node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeList",
                "undefine",
                "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                false);
        handleVoidContext(emitterVisitor);
    }

    private static Node singleUndefOperand(Node operand) {
        if (operand instanceof ListNode list && list.elements.size() == 1) {
            return list.elements.getFirst();
        }
        return operand;
    }

    private static boolean isScalarUndefTarget(Node operand) {
        if (operand instanceof OperatorNode op) {
            return op.operator.equals("$")
                    || op.operator.equals("pos")
                    || op.operator.equals("substr")
                    || op.operator.equals("vec");
        }
        if (operand instanceof BinaryOperatorNode bin) {
            return bin.operator.equals("[")
                    || bin.operator.equals("{")
                    || bin.operator.equals("->")
                    || bin.operator.equals("(");
        }
        return operand instanceof TernaryOperatorNode;
    }

    private static void emitScalarUndefAssignment(EmitterVisitor emitterVisitor, Node operand) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        int context = RuntimeContextType.SCALAR;
        if (operand instanceof BinaryOperatorNode bin) {
            boolean lvalueCall = bin.operator.equals("(")
                    || (bin.operator.equals("->")
                    && (bin.right instanceof ListNode
                    || (bin.right instanceof BinaryOperatorNode call && call.operator.equals("("))));
            if (lvalueCall) {
                context = RuntimeContextType.LVALUE;
            }
        } else if (operand instanceof TernaryOperatorNode) {
            context = RuntimeContextType.LVALUE;
        }
        operand.accept(emitterVisitor.with(context));
        // A stash entry is a typeglob, so `undef $Pkg::{name}` must empty the
        // whole glob instead of storing undef into it.  Everything else keeps
        // the plain scalar assignment.
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeGlob",
                "undefineScalarLvalue",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);
    }

    static void handleTimeRelatedOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        if (node.operand != null) {
            node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
        }
        emitterVisitor.pushCallContext();
        if (node.operator.equals("select")) {
            // A symbolic filehandle is resolved in the lexical package of the
            // call site.  Compiled subs do not otherwise update the dynamic
            // current-package state used by the generic runtime helper.
            emitterVisitor.pushCurrentPackage();
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/IOOperator",
                    "selectInPackage",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;ILjava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }
            return;
        }
        if (node.operator.equals("reset")) {
            emitterVisitor.pushCurrentPackage();
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/Operator",
                    "resetInPackage",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;ILjava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }
            return;
        }
        emitOperator(node, emitterVisitor);
    }

    /**
     * Handle the caller() operator with __SUB__ support for set_subname.
     * Pushes: args, context, __SUB__
     */
    static void handleCallerOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        if (node.operand != null) {
            node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
        }
        emitterVisitor.pushCallContext();
        
        // Push __SUB__ for set_subname support
        MethodVisitor mv = emitterVisitor.ctx.mv;
        String className = emitterVisitor.ctx.javaClassInfo.javaClassName;
        
        // Load 'this' (the current RuntimeCode instance)
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        
        // Retrieve this.__SUB__
        mv.visitFieldInsn(Opcodes.GETFIELD,
                className,
                "__SUB__",
                "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");
        
        // Create Perl undef if null (for code not inside a subroutine)
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "selfReferenceMaybeNull",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);
        
        emitOperator(node, emitterVisitor);
    }

    static void handlePrototypeOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        emitterVisitor.pushCurrentPackage();
        emitOperator(node, emitterVisitor);
    }

    static void handleRequireOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        // Push the compile-time current package so `require FILE` can compile
        // the loaded file in the correct namespace (Perl 5 semantics: `require
        // FILE` is evaluated in the caller's package). The JVM backend has
        // no thread-local "current sub's package" tracker for compiled subs,
        // so we embed the compile-time package string at every call site.
        emitterVisitor.pushCurrentPackage();
        emitterVisitor.ctx.mv.visitInsn(node.getBooleanAnnotation("requireFileScope")
                ? org.objectweb.asm.Opcodes.ICONST_1 : org.objectweb.asm.Opcodes.ICONST_0);
        int callSiteLine = emitterVisitor.ctx.errorUtil == null
                ? 0
                : emitterVisitor.ctx.errorUtil.getSourceLocationAccurate(node.tokenIndex).lineNumber();
        emitterVisitor.ctx.mv.visitLdcInsn(callSiteLine);
        emitterVisitor.ctx.mv.visitMethodInsn(
                org.objectweb.asm.Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/operators/ModuleOperators",
                "requireInPackage",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;ZI)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);
        // Match emitOperator's post-processing for context handling.
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            handleVoidContext(emitterVisitor);
        } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
            handleScalarContext(emitterVisitor, node);
        }
    }

    static void handleDoFileOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        // Accept the operand (filename) in scalar context
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
        // Push the context type (handles RUNTIME context properly)
        emitterVisitor.pushCallContext();
        // Push the compile-time current package so the loaded file compiles
        // in the caller's namespace (Perl 5 semantics for `do FILE`).
        emitterVisitor.pushCurrentPackage();
        emitterVisitor.ctx.mv.visitMethodInsn(
                org.objectweb.asm.Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/operators/ModuleOperators",
                "doFileInPackage",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;ILjava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                false);
        // Match emitOperator's post-processing for context handling.
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            handleVoidContext(emitterVisitor);
        } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
            handleScalarContext(emitterVisitor, node);
        }
    }

    static void handleStatOperator(EmitterVisitor emitterVisitor, OperatorNode node, String operator) {
        // stat/lstat have special scalar context behavior:
        // - Empty list (failure) -> "" (empty string)
        // - Non-empty list (success) -> 1 (true)

        if (node.operand instanceof IdentifierNode identNode &&
                identNode.name.equals("_")) {
            // stat _ or lstat _ - still use the old methods since they don't take args
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/Stat",
                    operator + "LastHandle",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            // Handle context - treat as list that needs conversion
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                // Convert with stat's special semantics
                emitterVisitor.ctx.mv.visitMethodInsn(
                        Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "statScalar",
                        "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
        } else {
            // stat EXPR or lstat EXPR - use context-aware methods
            node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
            emitterVisitor.pushCallContext();  // Push context onto stack
            emitterVisitor.ctx.mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/Stat",
                    operator,
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                    false);

            // Cast to the appropriate type for the bytecode verifier
            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                // In scalar context, stat returns RuntimeScalar
                emitterVisitor.ctx.mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.LIST) {
                // In list context, stat returns RuntimeList
                emitterVisitor.ctx.mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeList");
            }
            // In RUNTIME or VOID context, leave as RuntimeBase (no cast needed)

            // Handle void context
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            }
        }
    }

    /**
     * Handles standard unary operators with default processing logic.
     *
     * @param node           The operator node
     * @param operator       The operator string
     * @param emitterVisitor The visitor walking the AST
     */
    static void handleUnaryDefaultCase(OperatorNode node, String operator,
                                       EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        int operandContext = switch (operator) {
            case "preAutoIncrement", "postAutoIncrement", "postAutoIncrementVoid",
                    "preAutoDecrement", "postAutoDecrement" ->
                    RuntimeContextType.LVALUE;
            case "not", "!" -> RuntimeContextType.SCALAR;
            default -> RuntimeContextType.SCALAR;
        };
        if (operator.equals("not") || operator.equals("!")) {
            BooleanCallContext.markDirectCall(node.operand);
        }
        Node operand = node.operand;
        if (operandContext == RuntimeContextType.LVALUE
                && operand instanceof ListNode parenthesized && parenthesized.elements.size() == 1) {
            // `++($h->{k})`: the parentheses do not change which scalar is modified.
            operand = parenthesized.elements.getFirst();
        }
        operand.accept(emitterVisitor.with(operandContext));
        OperatorHandler operatorHandler = OperatorHandler.get(operator);
        if (operatorHandler != null) {
            emitOperatorWithKey(operator, node, emitterVisitor);
        } else {
            if (operator.equals("postAutoIncrementVoid")) {
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        operator,
                        "()V",
                        false);
                return;
            }
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    operator,
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            handleVoidContext(emitterVisitor);
        }
    }

    /**
     * A direct `!keys %tied` is boolean context, not ordinary scalar keys
     * context. Perl asks the hash for its scalar value (and thus its SCALAR
     * tie method) instead of iterating FIRSTKEY/NEXTKEY.
     */
    static void handleLogicalNot(OperatorNode node, EmitterVisitor emitterVisitor) {
        Node operand = node.operand;
        if (operand instanceof ListNode list && list.elements.size() == 1) {
            operand = list.elements.getFirst();
        }
        if (operand instanceof OperatorNode keys && "keys".equals(keys.operator)
                && keys.operand != null) {
            keys.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                    "keysBoolean", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            emitOperatorWithKey("not", node, emitterVisitor);
            return;
        }
        handleUnaryDefaultCase(node, "not", emitterVisitor);
    }

    /**
     * Handles the 'length' operator, which can be affected by 'use bytes'.
     *
     * @param node           The operator node
     * @param emitterVisitor The visitor walking the AST
     */
    static void handleLengthOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        Node lengthOperand = node.operand;
        if (lengthOperand instanceof ListNode list && !list.elements.isEmpty()) {
            lengthOperand = list.elements.getFirst();
        }
        if (lengthOperand instanceof OperatorNode declaration
                && "my".equals(declaration.operator)
                && declaration.operand instanceof OperatorNode aggregate
                && "@".equals(aggregate.operator)
                && aggregate.operand instanceof IdentifierNode identifier) {
            org.perlonjava.runtime.operators.StringOperators.warnLengthOnLexicalArray(identifier.name);
        }
        // Emit the operand in scalar context
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        // Check if 'use bytes' is in effect
        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleLengthOperator: Using lengthBytes (bytes pragma enabled)");
            // Use lengthBytes when bytes pragma is in effect
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "lengthBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleLengthOperator: Using normal length (bytes pragma not enabled)");
            // Use normal length
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "length",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    /**
     * Handles the 'chr' operator, which can be affected by 'use bytes'.
     *
     * @param node           The operator node
     * @param emitterVisitor The visitor walking the AST
     */
    static void handleChrOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        // Emit the operand in scalar context
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        // Check if 'use bytes' is in effect
        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleChrOperator: Using chrBytes (bytes pragma enabled)");
            // Use chrBytes when bytes pragma is in effect
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "chrBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleChrOperator: Using normal chr (bytes pragma not enabled)");
            // Use normal chr
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "chr",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    /**
     * Handles the 'ord' operator, which can be affected by 'use bytes'.
     *
     * @param node           The operator node
     * @param emitterVisitor The visitor walking the AST
     */
    static void handleOrdOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        // Emit the operand in scalar context
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        // Check if 'use bytes' is in effect
        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleOrdOperator: Using ordBytes (bytes pragma enabled)");
            // Use ordBytes when bytes pragma is in effect
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/ScalarOperators",
                    "ordBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleOrdOperator: Using normal ord (bytes pragma not enabled)");
            // Use normal ord
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/ScalarOperators",
                    "ord",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    /**
     * Handles the fc (case fold) operator with support for 'use bytes'.
     */
    static void handleFcOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "fcBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    isUnicodeStringsEnabled(emitterVisitor) ? "fcUnicode" : "fc",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    /**
     * Handles the lc (lowercase) operator with support for 'use bytes'.
     */
    static void handleLcOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "lcBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    isUnicodeStringsEnabled(emitterVisitor) ? "lcUnicode" : "lc",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    /**
     * Handles the uc (uppercase) operator with support for 'use bytes'.
     */
    static void handleUcOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "ucBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    isUnicodeStringsEnabled(emitterVisitor) ? "ucUnicode" : "uc",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    /**
     * Handles the lcfirst operator with support for 'use bytes'.
     */
    static void handleLcfirstOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "lcfirstBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    isUnicodeStringsEnabled(emitterVisitor) ? "lcfirstUnicode" : "lcfirst",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    /**
     * Handles the ucfirst operator with support for 'use bytes'.
     */
    static void handleUcfirstOperator(OperatorNode node, EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        node.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));

        if (emitterVisitor.ctx.symbolTable != null &&
                emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_BYTES)) {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    "ucfirstBytes",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/operators/StringOperators",
                    isUnicodeStringsEnabled(emitterVisitor) ? "ucfirstUnicode" : "ucfirst",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }
        handleVoidContext(emitterVisitor);
    }

    private static boolean isUnicodeStringsEnabled(EmitterVisitor emitterVisitor) {
        return emitterVisitor.ctx.symbolTable != null
                && emitterVisitor.ctx.symbolTable.isFeatureCategoryEnabled("unicode_strings");
    }

    /**
     * Handles array-specific unary builtin operators.
     *
     * @param emitterVisitor The visitor walking the AST
     * @param node           The operator node
     * @param operator       The operator string
     */
    static void handleArrayUnaryBuiltin(EmitterVisitor emitterVisitor, OperatorNode node,
                                        String operator) {
        Node operand = node.operand;
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleArrayUnaryBuiltin " + operand);
        if (operand instanceof ListNode listNode) {
            operand = listNode.elements.getFirst();
        }
        operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
        emitOperator(node, emitterVisitor);
    }

    /**
     * Handles creation of references (backslash operator).
     *
     * @param emitterVisitor The visitor walking the AST
     * @param node           The operator node
     */
    static void handleCreateReference(EmitterVisitor emitterVisitor, OperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        if (resultIsList(node)) {
            node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
            // Use flattenForRefgen() — Perl's distributive \(LIST) rule:
            // only flatten when the list is a single array/hash/range.
            // For multi-element lists (or scalar-only lists), distribute over
            // top-level items WITHOUT flattening. Fixes op/decl-refs.t 2nd-
            // retval-of-my-(\@f, @g)-is-@g and parallel state/our/local cases.
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "flattenForRefgen",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "createListReference",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                handleVoidContext(emitterVisitor);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR) {
                handleScalarContext(emitterVisitor, node);
            }
        } else {
            if (node.operand instanceof OperatorNode operatorNode &&
                    operatorNode.operator.equals("&")) {
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("Handle \\& " + operatorNode.operand);
                if (operatorNode.operand instanceof IdentifierNode identifierNode) {
                    emitterVisitor.ctx.mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                    emitterVisitor.ctx.mv.visitInsn(Opcodes.DUP);
                    emitterVisitor.ctx.mv.visitLdcInsn(identifierNode.name);
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "<init>",
                            "(Ljava/lang/String;)V",
                            false);
                    emitterVisitor.pushCurrentPackage();
                    Object annotated = operatorNode.getAnnotation("parseTimeCodeRef");
                    if (annotated instanceof RuntimeScalar codeRef
                            && emitterVisitor.ctx.javaClassInfo != null) {
                        RuntimeScalar codeSnapshot = new RuntimeScalar();
                        codeSnapshot.type = codeRef.type;
                        codeSnapshot.value = codeRef.value;
                        int padIndex = emitterVisitor.ctx.javaClassInfo.addPadConstant(codeSnapshot);
                        emitterVisitor.ctx.mv.visitLdcInsn(emitterVisitor.ctx.javaClassInfo.javaClassName);
                        emitterVisitor.ctx.mv.visitLdcInsn(padIndex);
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                                "getPadConstant",
                                "(Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                    } else {
                        emitterVisitor.ctx.mv.visitInsn(Opcodes.ACONST_NULL);
                    }
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "createCodeReference",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                } else if (operatorNode.operand instanceof OperatorNode ||
                        operatorNode.operand instanceof BlockNode ||
                        operatorNode.operand instanceof StringNode) {
                    operatorNode.operand.accept(emitterVisitor.with(RuntimeContextType.SCALAR));
                    emitterVisitor.pushCurrentPackage();
                    emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "createCodeReference",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                } else {
                    node.operand.accept(emitterVisitor.with(RuntimeContextType.LIST));
                }
            } else {
                // Determine context based on operand type
                // Function calls and scalar expressions should use SCALAR context
                // Arrays, hashes, and lists should use LIST context
                int contextType = RuntimeContextType.LIST;

                if (node.operand instanceof BinaryOperatorNode binOp && binOp.operator.equals("(")) {
                    // Function call - use SCALAR context to get single return value
                    contextType = RuntimeContextType.SCALAR;
                } else if (node.operand instanceof OperatorNode op && op.operator.equals("$")) {
                    // Scalar dereferences (\$$x, \${$x}) must autovivify under refgen.
                    contextType = !(op.operand instanceof IdentifierNode)
                            && !(op.operand instanceof StringNode)
                            ? RuntimeContextType.LVALUE : RuntimeContextType.SCALAR;
                } else if (node.operand instanceof OperatorNode op && op.operator.equals("*")) {
                    // *{EXPR} — EXPR is evaluated in scalar context (e.g. Symbol::qualify_to_ref's
                    // \*{ qualify $_[0], ... }). LIST context breaks the comma/ternary inside braces.
                    contextType = RuntimeContextType.SCALAR;
                } else if (node.operand instanceof OperatorNode op && op.operator.equals("substr")) {
                    // \substr(...) must retain the substring proxy so reftype()
                    // and assignment observe Perl's LVALUE reference.
                    contextType = RuntimeContextType.SCALAR;
                } else if (node.operand instanceof BinaryOperatorNode binOp && binOp.operator.equals("=")) {
                    contextType = RuntimeContextType.SCALAR;
                }

                if (node.operand instanceof StringNode strNode) {
                    // Per-optree scalar identities + pad-owner slots; see EmitLiteral.emitStringForRefToLiteral.
                    EmitLiteral.emitStringForRefToLiteral(
                            emitterVisitor.with(contextType).ctx, strNode);
                } else if (node.operand instanceof NumberNode numberNode) {
                    EmitLiteral.emitNumberForReference(emitterVisitor.ctx, numberNode);
                } else {
                    node.operand.accept(emitterVisitor.with(contextType));
                }

                // A forward jump can bypass a lexical declaration and leave
                // its JVM local slot null. Direct refgen (\$lexical) must
                // nevertheless create and retain a writable Perl undef cell.
                // Keep this scoped to named lexical scalar operands: element
                // proxies and non-vivifying references deliberately retain
                // their own missing-slot behavior.
                if (!Boolean.TRUE.equals(node.getAnnotation("nonVivifyingReference"))
                        && node.operand instanceof OperatorNode scalarOp
                        && scalarOp.operator.equals("$")
                        && scalarOp.operand instanceof IdentifierNode identifier) {
                    SymbolTable.SymbolEntry lexical = emitterVisitor.ctx.symbolTable
                            .getSymbolEntry("$" + identifier.name);
                    if (lexical != null && !"our".equals(lexical.decl())) {
                        emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                                "materializeLexicalCell",
                                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                                false);
                        emitterVisitor.ctx.mv.visitInsn(Opcodes.DUP);
                        emitterVisitor.ctx.mv.visitVarInsn(Opcodes.ASTORE, lexical.index());
                    }
                }

                // Always create a proper reference - don't special case CODE references
                emitterVisitor.ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                        Boolean.TRUE.equals(node.getAnnotation("nonVivifyingReference"))
                                ? "createReferenceNoVivify" : "createReference",
                        "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
            handleVoidContext(emitterVisitor);
        }
    }

    private static boolean resultIsList(OperatorNode node) {
        if (node.operand instanceof ListNode) {
            return true;
        }

        // Check for my/our/state/local with a list operand: \my ($a, $b), \my \($a, $b)
        if (node.operand instanceof OperatorNode opNode) {
            String op = opNode.operator;
            if ("my".equals(op) || "our".equals(op) || "state".equals(op) || "local".equals(op)) {
                if (opNode.operand instanceof ListNode) {
                    return true;
                }
            }
            // Built-in functions that return lists: \stat(...), \localtime, etc.
            // In Perl, \func distributes the \ over the list elements
            if ("stat".equals(op) || "lstat".equals(op) ||
                    "localtime".equals(op) || "gmtime".equals(op) ||
                    "caller".equals(op) || "each".equals(op) ||
                    "getpwnam".equals(op) || "getpwuid".equals(op) || "getpwent".equals(op) ||
                    "getgrnam".equals(op) || "getgrgid".equals(op) || "getgrent".equals(op) ||
                    "sort".equals(op) || "reverse".equals(op) ||
                    "keys".equals(op) || "values".equals(op)) {
                return true;
            }
        }

        // Check for slice operations: %x{...}, @x{...}, @x[...]
        if (node.operand instanceof BinaryOperatorNode binOp) {
            // Check if it's a hash slice "{" or array slice "["
            if ("{".equals(binOp.operator) || "[".equals(binOp.operator)) {
                // Check if the left side is % or @ operator
                if (binOp.left instanceof OperatorNode opNode) {
                    return "%".equals(opNode.operator) || "@".equals(opNode.operator);
                }
            }

            // Function calls with parens: \foo() distributes the \ over the returned list
            if ("(".equals(binOp.operator)) {
                return true;
            }

            // Check if it is an apply `->()`
            return binOp.operator.equals("->") && binOp.right instanceof ListNode;
        }

        return false;
    }

    static void emitUndef(MethodVisitor mv) {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/operators/Operator", "undef", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
    }

    // ... rest of the code remains the same ...
}
