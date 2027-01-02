package org.perlonjava.backend.bytecode;

import org.perlonjava.frontend.analysis.ConstantFoldingVisitor;
import org.perlonjava.frontend.analysis.BooleanCallContext;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.backend.jvm.ByteCodeSourceMapper;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class CompileBinaryOperator {
    static void visitBinaryOperator(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        int savedCallerLineOverride = bytecodeCompiler.callerLineTokenOverride;
        boolean booleanShortCircuit = node.operator.equals("&&") || node.operator.equals("and")
                || node.operator.equals("||") || node.operator.equals("or");
        if (booleanShortCircuit && savedCallerLineOverride <= 0) {
            bytecodeCompiler.callerLineTokenOverride =
                    node.left != null && node.left.getIndex() > 0
                            ? node.left.getIndex() - 1
                            : node.getIndex();
        }
        try {
            visitBinaryOperatorBody(bytecodeCompiler, node);
        } finally {
            bytecodeCompiler.callerLineTokenOverride = savedCallerLineOverride;
        }
    }

    private static void visitBinaryOperatorBody(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        // Track token index for error reporting
        bytecodeCompiler.currentTokenIndex = node.getIndex();

        // Single switch dispatches all named operators; avoids cascaded String.equals
        // for every operator that falls through to the arithmetic/comparison path.
        switch (node.operator) {
            case "binmode", "seek", "eof", "close", "fileno", "getc", "printf", "send":
                compileBinaryAsListOp(bytecodeCompiler, node);
                return;
            case "tell":
                compileTellBinaryOp(bytecodeCompiler, node);
                return;
            case "join", "join_interpolation":
                compileJoinBinaryOp(bytecodeCompiler, node);
                return;
            case "print", "say":
                compilePrintSay(bytecodeCompiler, node);
                return;
            case "sprintf":
                compileSprintf(bytecodeCompiler, node);
                return;
            case "push", "unshift":
                bytecodeCompiler.handlePushUnshift(node);
                return;
            case "+=", "-=", "*=", "/=", "%=", ".=",
                 "&=", "|=", "^=", "&.=", "|.=", "^.=",
                 "x=", "**=", "<<=", ">>=", "&&=", "||=", "//=", "^^=",
                 "binary&=", "binary|=", "binary^=":
                bytecodeCompiler.handleCompoundAssignment(node);
                return;
            case "=":
                CompileAssignment.compileAssignmentOperator(bytecodeCompiler, node);
                return;
            default:
                break;
        }

        // Chained comparisons (e.g. 1 < $x < 10) require special handling.
        if (isChainedComparison(node)) {
            compileChainedComparison(bytecodeCompiler, node);
            return;
        }


        // Handle -> operator specially for hashref/arrayref dereference
        if (node.operator.equals("->")) {
            if (node.right instanceof HashLiteralNode
                    && node.left instanceof OperatorNode sigil
                    && sigil.operator.equals("%")) {
                bytecodeCompiler.throwCompilerException("Can't use a hash as a reference");
                return;
            }
            bytecodeCompiler.currentTokenIndex = node.getIndex();  // Track token for error reporting

            if (node.right instanceof HashLiteralNode keyNode) {
                // Hashref dereference: $ref->{key}
                // left: scalar containing hash reference
                // right: HashLiteralNode containing key

                bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
                int scalarRefReg = bytecodeCompiler.lastResultReg;
                boolean storeTarget = node.getBooleanAnnotation("autovivificationStoreTarget")
                        || bytecodeCompiler.currentCallContext == RuntimeContextType.LVALUE
                        || bytecodeCompiler.currentCallContext == RuntimeContextType.LVALUE_LIST;

                if (keyNode.elements.isEmpty()) {
                    bytecodeCompiler.throwCompilerException("Hash dereference requires key");
                }

                if (keyNode.elements.size() > 1) {
                    int keyReg = bytecodeCompiler.compileMultidimensionalHashKey(keyNode);
                    bytecodeCompiler.lastResultReg = bytecodeCompiler.emitHashDerefGetWithKeyReg(
                            scalarRefReg, keyReg, node.getIndex(), storeTarget,
                            node.getBooleanAnnotation("autovivificationStoreIntermediate"));
                } else {
                    // Use helper for hash deref get (handles superoperator + fallback)
                    bytecodeCompiler.lastResultReg = bytecodeCompiler.emitHashDerefGet(
                            scalarRefReg, keyNode.elements.get(0), node.getIndex(), storeTarget,
                            node.getBooleanAnnotation("autovivificationStoreIntermediate"));
                }
                return;
            } else if (node.right instanceof ArrayLiteralNode indexNode) {
                // Arrayref dereference: $ref->[index]
                // left: scalar containing array reference
                // right: ArrayLiteralNode containing index

                bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
                int scalarRefReg = bytecodeCompiler.lastResultReg;
                boolean storeTarget = node.getBooleanAnnotation("autovivificationStoreTarget")
                        || bytecodeCompiler.currentCallContext == RuntimeContextType.LVALUE
                        || bytecodeCompiler.currentCallContext == RuntimeContextType.LVALUE_LIST;

                if (indexNode.elements.isEmpty()) {
                    bytecodeCompiler.throwCompilerException("Array dereference requires index");
                }

                // Use helper for array deref get (handles superoperator + fallback)
                Node indexExpr = indexNode.elements.size() == 1 ? indexNode.elements.get(0) : indexNode.asListNode();
                bytecodeCompiler.lastResultReg = bytecodeCompiler.emitArrayDerefGet(
                        scalarRefReg, indexExpr, node.getIndex(), storeTarget);
                return;
            }
            // Code reference call: $code->() or $code->(@args)
            // right is ListNode with arguments
            else if (node.right instanceof ListNode) {
                if (node.left instanceof BinaryOperatorNode methodResult
                        && "->".equals(methodResult.operator)
                        && methodResult.left instanceof OperatorNode invocant
                        && "shift".equals(invocant.operator)
                        && methodResult.right instanceof BinaryOperatorNode methodCall
                        && "(".equals(methodCall.operator)) {
                    methodResult.setAnnotation("bindMethodCoderef", true);
                }
                // Special case: eval { ... }->() is parsed as BinaryOperatorNode("->", SubroutineNode[useTryCatch], ListNode)
                // The interpreter compiles eval blocks inline (EVAL_TRY/END), so we should NOT emit CALL_SUB
                if (node.left instanceof SubroutineNode sn && sn.useTryCatch) {
                    node.left.accept(bytecodeCompiler);
                    return;
                }

                // Indirect calls evaluate arguments before the coderef expression.
                int argsReg = bytecodeCompiler.compileCallArguments(node.right);
                bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
                int coderefReg = bytecodeCompiler.lastResultReg;

                // Allocate result register
                int rd = bytecodeCompiler.allocateOutputRegister();

                // Emit CALL_SUB opcode
                // Use emitWithToken so pcToTokenIndex maps the call instruction to the
                // coderef's token index (call-site line), not the closing ')' line.
                int callSiteToken = effectiveCallerLineToken(
                        bytecodeCompiler, node,
                        bytecodeCompiler.statementTokenIndex > 0
                                ? bytecodeCompiler.statementTokenIndex
                                : node.left.getIndex());
                bytecodeCompiler.recordCallOperationToken(node.getIndex());
                if (callSiteToken > 0) {
                    bytecodeCompiler.emitWithToken(Opcodes.CALL_SUB, callSiteToken);
                } else {
                    bytecodeCompiler.emit(Opcodes.CALL_SUB);
                }
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(coderefReg);
                bytecodeCompiler.emitReg(argsReg);
                int callContext = BooleanCallContext.callContext(
                        node, bytecodeCompiler.currentCallContext);
                if (callContext == RuntimeContextType.LIST
                        && bytecodeCompiler.isCompilingForeachList()
                        && directCallIsLvalue(bytecodeCompiler, node)) {
                    callContext = RuntimeContextType.LVALUE_LIST;
                }
                bytecodeCompiler.emit(callContext);

                bytecodeCompiler.lastResultReg = rd;
                return;
            }
            // Method call: ->method() or ->$method()
            // right is BinaryOperatorNode with operator "("
            else if (node.right instanceof BinaryOperatorNode rightCall) {
                if (rightCall.operator.equals("(")) {
                    // object.call(method, arguments, context)
                    Node invocantNode = node.left;
                    Node methodNode = rightCall.left;
                    Node argsNode = rightCall.right;

                    // Convert class name to string if needed: Class->method()
                    if (invocantNode instanceof IdentifierNode) {
                        // Perl strips a trailing `::` from a bareword class name:
                        //   Foo::->bar()  is equivalent to  Foo->bar()
                        String className = ((IdentifierNode) invocantNode).name;
                        if (className.length() > 2 && className.endsWith("::")) {
                            className = className.substring(0, className.length() - 2);
                        }
                        invocantNode = new StringNode(className, invocantNode.getIndex());
                    }

                    boolean holdInvocantDuringArguments = false;
                    if (invocantNode instanceof BinaryOperatorNode innerArrow
                            && "->".equals(innerArrow.operator)
                            && innerArrow.right instanceof BinaryOperatorNode innerCall
                            && "(".equals(innerCall.operator)) {
                        holdInvocantDuringArguments = true;
                        innerArrow.setAnnotation("wantedObjectContext", true);
                    }

                    // Convert method name to string if needed
                    if (methodNode instanceof OperatorNode methodOp) {
                        // &method is introduced by parser if method is predeclared
                        if (methodOp.operator.equals("&")) {
                            methodNode = methodOp.operand;
                        }
                    }
                    if (methodNode instanceof IdentifierNode) {
                        String methodName = ((IdentifierNode) methodNode).name;
                        if (methodName.startsWith("SUPER::") && methodNode.getIndex() > 0) {
                            String lexicalPackage = bytecodeCompiler.getCurrentPackage();
                            if (lexicalPackage == null || lexicalPackage.isEmpty()) {
                                lexicalPackage = ByteCodeSourceMapper.getPackageAtLocation(
                                        bytecodeCompiler.sourceName, methodNode.getIndex());
                            }
                            methodName = lexicalPackage + "::" + methodName;
                        }
                        if (node.getBooleanAnnotation("indirectBlockMethod")) {
                            methodName = RuntimeCode.indirectBlockMethodName(methodName);
                        }
                        methodNode = new StringNode(methodName, methodNode.getIndex());
                    }

                    // OBJECT retains scalar wantarray semantics while allowing
                    // an lvalue subroutine used as an invocant to preserve its
                    // returned storage through the following dispatch.
                    bytecodeCompiler.compileNode(invocantNode, -1, RuntimeContextType.OBJECT);
                    int invocantReg = bytecodeCompiler.lastResultReg;
                    if (holdInvocantDuringArguments) {
                        bytecodeCompiler.emit(Opcodes.HOLD_METHOD_INVOCANT);
                        bytecodeCompiler.emitReg(invocantReg);
                    }

                    // Compile method name in scalar context
                    bytecodeCompiler.compileNode(methodNode, -1, RuntimeContextType.SCALAR);
                    int methodReg = bytecodeCompiler.lastResultReg;

                    // Get currentSub (__SUB__ for SUPER:: resolution)
                    int currentSubReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.LOAD_GLOBAL_CODE);
                    bytecodeCompiler.emitReg(currentSubReg);
                    int subIdx = bytecodeCompiler.addToStringPool("__SUB__");
                    bytecodeCompiler.emit(subIdx);

                    // Compile arguments in list context
                    int argsReg = bytecodeCompiler.compileCallArguments(argsNode);

                    // Allocate result register
                    int rd = bytecodeCompiler.allocateOutputRegister();

                    // Emit CALL_METHOD. Perl reports ordinary method calls at
                    // the expression start, but literal anon sub/block
                    // arguments report the block/arg line.
                    int callSiteToken = effectiveCallerLineToken(
                            bytecodeCompiler, node,
                    methodCallerLineCallSiteToken(node,
                            bytecodeCompiler.statementTokenIndex));
                    if (callSiteToken > 0) {
                        bytecodeCompiler.emitWithToken(Opcodes.CALL_METHOD, callSiteToken);
                    } else {
                        bytecodeCompiler.emit(Opcodes.CALL_METHOD);
                    }
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(invocantReg);
                    bytecodeCompiler.emitReg(methodReg);
                    bytecodeCompiler.emitReg(currentSubReg);
                    bytecodeCompiler.emitReg(argsReg);
                    bytecodeCompiler.emit(node.getBooleanAnnotation("wantedObjectContext")
                            ? RuntimeContextType.OBJECT
                            : node.getBooleanAnnotation("bindMethodCoderef")
                            ? RuntimeContextType.METHOD_CODEREF
                            : node.getBooleanAnnotation("inheritRawCallContext")
                            ? RuntimeContextType.INHERITED
                            : BooleanCallContext.callContext(node, bytecodeCompiler.currentCallContext));
                    bytecodeCompiler.emit(bytecodeCompiler.addToStringPool(
                            encodeAutoboxBindings(node.getAnnotation("autoboxBindings"))));
                    if (holdInvocantDuringArguments) {
                        bytecodeCompiler.emit(Opcodes.RELEASE_METHOD_INVOCANT);
                    }

                    bytecodeCompiler.lastResultReg = rd;
                    return;
                }
            }
            // Otherwise, fall through to normal -> handling (method call)
        }

        // Handle [] operator for array access
        // Must be before automatic operand compilation to handle array slices
        if (node.operator.equals("[")) {
            bytecodeCompiler.currentTokenIndex = node.getIndex();

            // Check if this is an array slice: @array[indices]
            if (node.left instanceof OperatorNode leftOp) {
                if (leftOp.operator.equals("@")) {
                    // This is an array slice - handle it specially
                    bytecodeCompiler.handleArraySlice(node, leftOp);
                    return;
                }

                // Index/value slice: %array[indices] (and postfix ->%[...] parses into this form)
                if (leftOp.operator.equals("%")) {
                    bytecodeCompiler.handleArrayKeyValueSlice(node, leftOp);
                    return;
                }

                // Handle normal array element access: $array[index]
                if (leftOp.operator.equals("$") && leftOp.operand instanceof IdentifierNode) {
                    bytecodeCompiler.handleArrayElementAccess(node, leftOp);
                    return;
                }

                // Handle symbolic array element access: ${"name"}[index] or ${$ref}[index]
                // In Perl, ${EXPR}[index] does NOT call scalarDeref on EXPR.
                // Instead, it evaluates EXPR and applies the subscript directly.
                // This allows ${$aref}[0] to work even though ${$aref} alone would fail.
                if (leftOp.operator.equals("$") && leftOp.operand instanceof BlockNode blockNode) {
                    bytecodeCompiler.handleSymbolicArrayElementAccess(node, blockNode);
                    return;
                }
            }

            // Handle ListNode case: (expr)[indices] like (caller(0))[0] or (1,2,3,4)[1,2]
            // Use proper list slice semantics: evaluate list, then slice by indices
            if (node.left instanceof ListNode
                    || node.left instanceof BinaryOperatorNode call && call.operator.equals("(")) {
                // Compile the list-producing expression in LIST context.
                bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.LIST);
                int listReg = bytecodeCompiler.lastResultReg;

                // Compile the indices in LIST context
                ListNode indices = ((ArrayLiteralNode) node.right).asListNode();
                bytecodeCompiler.compileNode(indices, -1, RuntimeContextType.LIST);
                int indicesReg = bytecodeCompiler.lastResultReg;

                // Emit LIST_SLICE opcode: rd = list.getSlice(indices)
                int sliceReg = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.LIST_SLICE);
                bytecodeCompiler.emitReg(sliceReg);
                bytecodeCompiler.emitReg(listReg);
                bytecodeCompiler.emitReg(indicesReg);

                // Handle context conversion: LIST_SLICE returns a RuntimeList,
                // but in scalar context we need to extract the scalar value
                if (bytecodeCompiler.currentCallContext == RuntimeContextType.SCALAR) {
                    int scalarReg = bytecodeCompiler.allocateOutputRegister();
                    bytecodeCompiler.emit(Opcodes.LIST_TO_SCALAR);
                    bytecodeCompiler.emitReg(scalarReg);
                    bytecodeCompiler.emitReg(sliceReg);
                    bytecodeCompiler.lastResultReg = scalarReg;
                } else {
                    bytecodeCompiler.lastResultReg = sliceReg;
                }
                return;
            }

            // Handle general case: expr[index]
            // This covers cases like $matrix[1][0] where $matrix[1] is an expression
            bytecodeCompiler.handleGeneralArrayAccess(node);
            return;
        }

        // Handle {} operator specially for hash slice operations
        // Must be before automatic operand compilation to avoid compiling @ operator
        if (node.operator.equals("{")) {
            bytecodeCompiler.currentTokenIndex = node.getIndex();

            // Check if this is a hash slice: @hash{keys} or @$hashref{keys}
            if (node.left instanceof OperatorNode leftOp) {
                if (leftOp.operator.equals("@")) {
                    // This is a hash slice - handle it specially
                    bytecodeCompiler.handleHashSlice(node, leftOp);
                    return;
                }

                // Key/value slice: %hash{keys} (and postfix ->%{...} parses into this form)
                if (leftOp.operator.equals("%")) {
                    bytecodeCompiler.handleHashKeyValueSlice(node, leftOp);
                    return;
                }

                // Handle normal hash element access: $hash{key}
                if (leftOp.operator.equals("$") && leftOp.operand instanceof IdentifierNode) {
                    bytecodeCompiler.handleHashElementAccess(node, leftOp);
                    return;
                }
            }

            // Handle general case: expr{key}
            // This covers cases like $hash{outer}{inner} where $hash{outer} is an expression
            bytecodeCompiler.handleGeneralHashAccess(node);
            return;
        }

        if (node.operator.equals("(") || node.operator.equals("()")) {
            // The parser records a bare statement label on this call node.  The
            // direct-call opcode is emitted from its nested '&' node, so pass the
            // diagnostic-only hint down before compiling that operand.
            Object precedingLabel = node.getAnnotation("precedingLabel");
            if (precedingLabel instanceof String label
                    && node.left instanceof OperatorNode operatorNode
                    && operatorNode.operator.equals("&")
                    && operatorNode.getBooleanAnnotation("directNamedCall")) {
                operatorNode.setAnnotation("precedingLabel", label);
            }
            bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
            int rs1 = bytecodeCompiler.lastResultReg;

            // A dynamic `$sub(...)` call is a CODE dereference before it is a
            // call.  Under strict refs, a string invocant must be rejected
            // before dispatch; otherwise it is resolved as a symbolic CODE ref.
            String hiddenVarName = node.left instanceof OperatorNode lexical
                    && lexical.operator.equals("$")
                    && lexical.getAnnotation("hiddenVarName") instanceof String hidden
                    ? hidden : null;
            if (node.left instanceof OperatorNode op && op.operator.equals("$")
                    && (hiddenVarName == null
                    || !hiddenVarName.contains("__lexmethod_")
                    && bytecodeCompiler.evalBlockDepth == 0)) {
                boolean strictRefs = bytecodeCompiler.isStrictRefsEnabled();
                int codeRefReg = bytecodeCompiler.allocateRegister();
                if (strictRefs) {
                    bytecodeCompiler.emit(Opcodes.CODE_DEREF_STRICT);
                    bytecodeCompiler.emitReg(codeRefReg);
                    bytecodeCompiler.emitReg(rs1);
                } else {
                    int pkgIdx = bytecodeCompiler.addToStringPool(bytecodeCompiler.getCurrentPackage());
                    bytecodeCompiler.emit(Opcodes.CODE_DEREF_NONSTRICT);
                    bytecodeCompiler.emitReg(codeRefReg);
                    bytecodeCompiler.emitReg(rs1);
                    bytecodeCompiler.emit(pkgIdx);
                }
                rs1 = codeRefReg;
            }

            int savedCallerLineOverride = bytecodeCompiler.callerLineTokenOverride;
            if (node.right instanceof ListNode outerArgs && outerArgs.elements.size() >= 2
                    && unwrapScalarAnonymousInvocation(outerArgs.elements.get(0)) instanceof BinaryOperatorNode invocation
                    && "->".equals(invocation.operator)
                    && invocation.left instanceof SubroutineNode
                    && outerArgs.elements.get(1) instanceof AbstractNode lineNode
                    && lineNode.getBooleanAnnotation("sourcePseudoLine")) {
                Node followingArgument = outerArgs.elements.size() > 2
                        ? outerArgs.elements.get(2) : null;
                invocation.setAnnotation("callerLineTokenOverride",
                        pseudoLineCallSiteToken(bytecodeCompiler.errorUtil, lineNode, followingArgument));
            }
            if (savedCallerLineOverride <= 0 && node.left != null && node.left.getIndex() > 0) {
                bytecodeCompiler.callerLineTokenOverride = node.left.getIndex();
            }
            int rs2;
            try {
                rs2 = bytecodeCompiler.compileCallArguments(node.right);
            } finally {
                bytecodeCompiler.callerLineTokenOverride = savedCallerLineOverride;
            }

            // Check if this is a &func (no parens) call that should share caller's @_
            boolean shareCallerArgs = node.getBooleanAnnotation("shareCallerArgs");

            // Emit CALL_SUB or CALL_SUB_SHARE_ARGS opcode. Perl reports the
            // expression start for ordinary multi-line calls, but literal anon
            // sub/block arguments and &-prototype calls report the block/arg line.
            int callSiteToken = effectiveCallerLineToken(
                    bytecodeCompiler, node,
                    callerLineCallSiteToken(node, bytecodeCompiler.statementTokenIndex));
            int savedCallContext = bytecodeCompiler.currentCallContext;
            if (savedCallContext == RuntimeContextType.LIST
                    && bytecodeCompiler.isCompilingForeachList()
                    && directCallIsLvalue(bytecodeCompiler, node)) {
                bytecodeCompiler.currentCallContext = RuntimeContextType.LVALUE_LIST;
            }
            if (node.operator.equals("(") || node.operator.equals("()")) {
                bytecodeCompiler.currentCallContext = BooleanCallContext.callContext(
                        node, bytecodeCompiler.currentCallContext);
            }
            int rd;
            try {
                rd = CompileBinaryOperatorHelper.compileBinaryOperatorSwitch(
                        bytecodeCompiler, node, rs1, rs2, callSiteToken,
                        shareCallerArgs);
            } finally {
                bytecodeCompiler.currentCallContext = savedCallContext;
            }
            bytecodeCompiler.lastResultReg = rd;
            return;
        }

        // Handle short-circuit operators specially - don't compile right operand yet!
        // But first, try constant folding: if LHS is a compile-time constant, eliminate the branch.
        if (node.operator.equals("&&") || node.operator.equals("and") ||
                node.operator.equals("||") || node.operator.equals("or") ||
                node.operator.equals("//")) {
            Node foldedLHS = ConstantFoldingVisitor.foldConstants(node.left);
            RuntimeScalar constantLHS = ConstantFoldingVisitor.getConstantValue(foldedLHS);
            if (constantLHS != null) {
                boolean testResult;
                if (node.operator.equals("//")) {
                    testResult = constantLHS.getDefinedBoolean();
                } else {
                    testResult = constantLHS.getBoolean();
                }
                // For &&/and: true → emit RHS, false → emit LHS
                // For ||/or: true → emit LHS, false → emit RHS
                // For //: defined → emit LHS, undef → emit RHS
                boolean emitLHS;
                if (node.operator.equals("&&") || node.operator.equals("and")) {
                    emitLHS = !testResult;
                } else {
                    emitLHS = testResult;
                }
                if (emitLHS) {
                    bytecodeCompiler.compileNode(foldedLHS, -1, bytecodeCompiler.currentCallContext);
                } else {
                    bytecodeCompiler.compileNode(node.right, -1, bytecodeCompiler.currentCallContext);
                }
                return;
            }
        }

        if (node.operator.equals("&&") || node.operator.equals("and")) {
            int rd = bytecodeCompiler.allocateOutputRegister();

            bytecodeCompiler.compileNode(node.left, rd, RuntimeContextType.SCALAR);
            int rs1 = bytecodeCompiler.lastResultReg;
            bytecodeCompiler.emitAliasWithTarget(rd, rs1);

            int skipRightPos = bytecodeCompiler.bytecodeSize;
            bytecodeCompiler.emit(bytecodeCompiler.gotoIfFalseOpcode());
            bytecodeCompiler.emitReg(rd);
            bytecodeCompiler.emitInt(0);

            // LHS is scalar for the boolean test; RHS uses this operator's context (LIST/SCALAR/
            // VOID/RUNTIME) — perlop: context propagates to the right operand (//: EXPR2 in //).
            bytecodeCompiler.compileNode(node.right, rd, bytecodeCompiler.currentCallContext);
            int rs2 = bytecodeCompiler.lastResultReg;
            if (rs2 >= 0) {
                bytecodeCompiler.emitAliasWithTarget(rd, rs2);
            }

            int skipRightTarget = bytecodeCompiler.bytecodeSize;
            bytecodeCompiler.patchIntOffset(skipRightPos + 2, skipRightTarget);

            bytecodeCompiler.lastResultReg = rd;
            return;
        }

        if (node.operator.equals("||") || node.operator.equals("or")) {
            int rd = bytecodeCompiler.allocateOutputRegister();

            bytecodeCompiler.compileNode(node.left, rd, RuntimeContextType.SCALAR);
            int rs1 = bytecodeCompiler.lastResultReg;
            bytecodeCompiler.emitAliasWithTarget(rd, rs1);

            int skipRightPos = bytecodeCompiler.bytecodeSize;
            bytecodeCompiler.emit(bytecodeCompiler.gotoIfTrueOpcode());
            bytecodeCompiler.emitReg(rd);
            bytecodeCompiler.emitInt(0);

            // LHS scalar for truth test; RHS in this operator's context — see && branch above.
            bytecodeCompiler.compileNode(node.right, rd, bytecodeCompiler.currentCallContext);
            int rs2 = bytecodeCompiler.lastResultReg;
            if (rs2 >= 0) {
                bytecodeCompiler.emitAliasWithTarget(rd, rs2);
            }

            int skipRightTarget = bytecodeCompiler.bytecodeSize;
            bytecodeCompiler.patchIntOffset(skipRightPos + 2, skipRightTarget);

            bytecodeCompiler.lastResultReg = rd;
            return;
        }

        if (node.operator.equals("//")) {
            int rd = bytecodeCompiler.allocateOutputRegister();

            bytecodeCompiler.compileNode(node.left, rd, RuntimeContextType.SCALAR);
            int rs1 = bytecodeCompiler.lastResultReg;
            bytecodeCompiler.emitAliasWithTarget(rd, rs1);

            int definedReg = bytecodeCompiler.allocateRegister();
            bytecodeCompiler.emit(Opcodes.DEFINED);
            bytecodeCompiler.emitReg(definedReg);
            bytecodeCompiler.emitReg(rd);

            int skipRightPos = bytecodeCompiler.bytecodeSize;
            bytecodeCompiler.emit(Opcodes.GOTO_IF_TRUE);
            bytecodeCompiler.emitReg(definedReg);
            bytecodeCompiler.emitInt(0);

            // LHS scalar for definedness; RHS in this operator's context — see && branch above.
            bytecodeCompiler.compileNode(node.right, rd, bytecodeCompiler.currentCallContext);
            int rs2 = bytecodeCompiler.lastResultReg;
            if (rs2 >= 0) {
                bytecodeCompiler.emitAliasWithTarget(rd, rs2);
            }

            int skipRightTarget = bytecodeCompiler.bytecodeSize;
            bytecodeCompiler.patchIntOffset(skipRightPos + 2, skipRightTarget);

            bytecodeCompiler.lastResultReg = rd;
            return;
        }

        // Handle =~ and !~ binding with regex operators
        // When we have: $string =~ s/pattern/replacement/flags
        // The right side is: OperatorNode(replaceRegex, ListNode[pattern, replacement, flags])
        // We need to add $string to the operand list and compile the operator
        if ((node.operator.equals("=~") || node.operator.equals("!~"))
                && node.right instanceof OperatorNode rightOp) {
            if (rightOp.operand instanceof ListNode originalList
                    && !rightOp.operator.equals("quoteRegex")) {
                // Check if it's a regex operator (replaceRegex, matchRegex, tr, transliterate)
                if (rightOp.operator.equals("replaceRegex")
                        || rightOp.operator.equals("matchRegex")
                        || rightOp.operator.equals("tr")
                        || rightOp.operator.equals("transliterate")) {

                    // For !~, check for s///r and y///r which don't make sense (mirrors JVM handleNotBindRegex)
                    if (node.operator.equals("!~")) {
                        if ((rightOp.operator.equals("tr") || rightOp.operator.equals("transliterate"))
                                && originalList.elements.size() >= 3
                                && originalList.elements.get(2) instanceof StringNode) {
                            String mods = ((StringNode) originalList.elements.get(2)).value;
                            if (mods.contains("r")) {
                                bytecodeCompiler.throwCompilerException("Using !~ with tr///r doesn't make sense");
                            }
                        }
                        if (rightOp.operator.equals("replaceRegex")
                                && originalList.elements.size() >= 2
                                && originalList.elements.get(1) instanceof StringNode) {
                            String mods = ((StringNode) originalList.elements.get(1)).value;
                            if (mods.contains("r")) {
                                bytecodeCompiler.throwCompilerException("Using !~ with s///r doesn't make sense");
                            }
                        }
                    }

                    // Create a copy of the operand list and add the left side (string)
                    ListNode boundList = new ListNode(new java.util.ArrayList<>(originalList.elements), originalList.tokenIndex);
                    boundList.handle = originalList.handle;
                    if (originalList.annotations != null) {
                        boundList.annotations = new java.util.HashMap<>(
                                originalList.annotations);
                    }
                    boundList.elements.add(node.left);

                    // Create a new OperatorNode with the modified operand list
                    OperatorNode boundOp = new OperatorNode(rightOp.operator, boundList, rightOp.tokenIndex);
                    boundOp.id = rightOp.id;
                    if (rightOp.annotations != null) {
                        boundOp.annotations = new java.util.HashMap<>(rightOp.annotations);
                    }

                    // For !~, we need to negate the result
                    if (node.operator.equals("!~")) {
                        bytecodeCompiler.compileNode(boundOp, -1, bytecodeCompiler.currentCallContext);
                        int matchReg = bytecodeCompiler.lastResultReg;

                        // Negate the result
                        int rd = bytecodeCompiler.allocateOutputRegister();
                        bytecodeCompiler.emit(Opcodes.NOT);
                        bytecodeCompiler.emitReg(rd);
                        bytecodeCompiler.emitReg(matchReg);
                        bytecodeCompiler.lastResultReg = rd;
                    } else {
                        // For =~, just compile the bound operator
                        boundOp.accept(bytecodeCompiler);
                    }

                    return;
                }
            }
        }

        // Handle split specially: each argument (EXPR, LIMIT) should be in SCALAR context,
        // but the result is assembled into a list for the SPLIT opcode.
        // This ensures `split //, reverse $str` evaluates `reverse` in scalar context
        // (string reverse) not list context (list reverse).
        if (node.operator.equals("split")) {
            bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
            int rs1 = bytecodeCompiler.lastResultReg;

            int rs2;
            if (node.right instanceof ListNode listNode && !listNode.elements.isEmpty()) {
                // Compile each element in SCALAR context, then assemble into a list
                java.util.List<Integer> argRegs = new java.util.ArrayList<>();
                for (Node element : listNode.elements) {
                    bytecodeCompiler.compileNode(element, -1, RuntimeContextType.SCALAR);
                    argRegs.add(bytecodeCompiler.lastResultReg);
                }
                int implicitLimit = bytecodeCompiler.getSplitAssignmentLimit();
                if (listNode.elements.size() == 1 && implicitLimit > 0) {
                    int limitReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.LOAD_INT);
                    bytecodeCompiler.emitReg(limitReg);
                    bytecodeCompiler.emitInt(-1);
                    argRegs.add(limitReg);
                }
                rs2 = bytecodeCompiler.allocateRegister();
                bytecodeCompiler.emit(Opcodes.CREATE_LIST);
                bytecodeCompiler.emitReg(rs2);
                bytecodeCompiler.emit(argRegs.size());
                for (int argReg : argRegs) {
                    bytecodeCompiler.emitReg(argReg);
                }
            } else {
                bytecodeCompiler.compileNode(node.right, -1, RuntimeContextType.SCALAR);
                rs2 = bytecodeCompiler.lastResultReg;
            }

            int rd = CompileBinaryOperatorHelper.compileBinaryOperatorSwitch(
                    bytecodeCompiler, node, rs1, rs2, node.getIndex());
            bytecodeCompiler.lastResultReg = rd;
            return;
        }

        // Compile operands of ordinary binary operators in scalar context.
        // The JVM backend does the same: comparison, concatenation, repeat,
        // range, arithmetic, and bitwise operators all scalarize each operand,
        // regardless of the context in which the result is consumed. This is
        // especially important for calls parsed before an eval STRING import
        // has made their prototypes visible.
        // For grep/map/sort/all/any, the right operand (list) must always be in LIST context
        // and the left operand (closure) in SCALAR context, matching the JVM backend.
        boolean isListOp = switch (node.operator) {
            case "grep", "map", "sort", "all", "any" -> true;
            default -> false;
        };
        int outerCtx = node.getBooleanAnnotation("forceScalarRange")
                ? RuntimeContextType.SCALAR : bytecodeCompiler.currentCallContext;
        // Only a syntactic list on the left of x gets list context. A call
        // such as f() x 4 repeats its scalar result even inside an argument list.
        // Match EmitOperator.handleRepeat in the JVM backend.
        int leftCtx = switch (node.operator) {
            case "x" -> node.left instanceof ListNode
                    && outerCtx != RuntimeContextType.SCALAR
                    && outerCtx != RuntimeContextType.VOID
                    ? RuntimeContextType.LIST : RuntimeContextType.SCALAR;
            // Preserve the actual scalar slot: bless may publish metadata through
            // a threads::shared scalar and must not operate on a temporary copy.
            case "bless", "blessClassInstance" -> isDirectScalarLvalue(node.left)
                    ? RuntimeContextType.LVALUE : RuntimeContextType.SCALAR;
            default -> RuntimeContextType.SCALAR;
        };
        if (node.operator.equals("~~") && isArrayLikeNode(node.left)) {
            // OBJECT is scalar-like to Perl calls but keeps a bare aggregate
            // as RuntimeArray/RuntimeHash rather than scalarizing it to size.
            leftCtx = RuntimeContextType.OBJECT;
        }
        // Anonymous lexical and aggregate-element handles have no globName,
        // but Perl includes their source spelling in $.-context diagnostics.
        // Set it before resolving the handle: resolving a glob can otherwise
        // retire the previous statement's one-shot diagnostic state.
        if (node.operator.equals("readline")) {
            Object handleName = node.getAnnotation("handleName");
            if (handleName instanceof String name) {
                bytecodeCompiler.emit(Opcodes.SET_LAST_READLINE_HANDLE_NAME);
                bytecodeCompiler.emit(bytecodeCompiler.addToStringPool(name));
            }
        }

        boolean rangeOrFlipFlop = node.operator.equals("..") || node.operator.equals("...");
        int rs1;
        if (rangeOrFlipFlop && node.left instanceof OperatorNode regex
                && "quoteRegex".equals(regex.operator)) {
            // A bare regex endpoint in scalar range syntax is a match against $_,
            // matching the JVM backend's flip-flop operand lowering.
            rs1 = CompileOperator.compileImplicitRegexMatch(bytecodeCompiler, regex);
        } else {
            bytecodeCompiler.compileNode(node.left, -1, leftCtx);
            rs1 = bytecodeCompiler.lastResultReg;
        }

        int rightCtx;
        if (isListOp) {
            rightCtx = RuntimeContextType.LIST;
        } else {
            rightCtx = RuntimeContextType.SCALAR;
        }
        if (node.operator.equals("~~") && isArrayLikeNode(node.right)) {
            rightCtx = RuntimeContextType.OBJECT;
        }
        Node rightNode = node.right;
        if (node.operator.equals("~~") && rightNode instanceof SubroutineNode subroutine) {
            subroutine.setAnnotation("smartmatchPredicate", true);
        }
        if (node.operator.equals("isa") && rightNode instanceof IdentifierNode identifier) {
            // The RHS package name of the feature 'isa' operator is a
            // class-name bareword even under strict subs. Match the JVM
            // backend by compiling it as a string constant.
            rightNode = new StringNode(identifier.name, identifier.getIndex());
        }
        int rs2;
        if (rangeOrFlipFlop && rightNode instanceof OperatorNode regex
                && "quoteRegex".equals(regex.operator)) {
            rs2 = CompileOperator.compileImplicitRegexMatch(bytecodeCompiler, regex);
        } else {
            bytecodeCompiler.compileNode(rightNode, -1, rightCtx);
            rs2 = bytecodeCompiler.lastResultReg;
        }

        // Emit opcode based on operator (delegated to helper method)
        // In list context, both forms are range operators.  In scalar context
        // both are stateful flip-flops; `...` only changes when the right
        // operand starts being considered.  Subroutine bodies start in
        // RUNTIME context, so defer that choice to the opcode handler.
        int rd = rangeOrFlipFlop
                ? CompileBinaryOperatorHelper.compileRangeOrFlipFlop(
                        bytecodeCompiler, node.operator, rs1, rs2, node.getIndex(), outerCtx,
                        node.left instanceof NumberNode, node.right instanceof NumberNode,
                        true)
                : CompileBinaryOperatorHelper.compileBinaryOperatorSwitch(
                        bytecodeCompiler, node, rs1, rs2, node.getIndex());


        bytecodeCompiler.lastResultReg = rd;
    }

    private static String encodeAutoboxBindings(Object annotation) {
        if (!(annotation instanceof Map<?, ?> bindings) || bindings.isEmpty()) return "";
        StringBuilder encoded = new StringBuilder();
        for (var entry : bindings.entrySet()) {
            if (!(entry.getKey() instanceof String type)
                    || !(entry.getValue() instanceof List<?> classes)) continue;
            if (!encoded.isEmpty()) encoded.append(';');
            encoded.append(type).append('=');
            boolean first = true;
            for (Object value : classes) {
                if (!(value instanceof String className)) continue;
                if (!first) encoded.append('|');
                encoded.append(className);
                first = false;
            }
        }
        return encoded.toString();
    }


    private static final List<String> CHAIN_COMPARISON_OPS =
            Arrays.asList("<", ">", "<=", ">=", "lt", "gt", "le", "ge");
    private static final List<String> CHAIN_EQUALITY_OPS =
            Arrays.asList("==", "!=", "===", "!==", "eq", "ne", "equ", "neu");

    private static boolean isChainedComparison(BinaryOperatorNode node) {
        if (!(node.left instanceof BinaryOperatorNode left)) {
            return false;
        }
        boolean equality = CHAIN_EQUALITY_OPS.contains(node.operator);
        boolean comparison = CHAIN_COMPARISON_OPS.contains(node.operator);
        if (!equality && !comparison) {
            return false;
        }
        return (equality && CHAIN_EQUALITY_OPS.contains(left.operator))
                || (comparison && CHAIN_COMPARISON_OPS.contains(left.operator));
    }

    private static void compileChainedComparison(BytecodeCompiler bytecodeCompiler,
                                                  BinaryOperatorNode node) {
        List<Node> operands = new ArrayList<>();
        List<String> operators = new ArrayList<>();
        BinaryOperatorNode current = node;
        boolean equality = CHAIN_EQUALITY_OPS.contains(node.operator);
        while (true) {
            operators.add(0, current.operator);
            operands.add(0, current.right);
            if (current.left instanceof BinaryOperatorNode left
                    && ((equality && CHAIN_EQUALITY_OPS.contains(left.operator))
                        || (!equality && CHAIN_COMPARISON_OPS.contains(left.operator)))) {
                current = left;
            } else {
                operands.add(0, current.left);
                break;
            }
        }

        int resultReg = bytecodeCompiler.allocateOutputRegister();
        bytecodeCompiler.compileNode(operands.get(0), -1, RuntimeContextType.SCALAR);
        int leftReg = bytecodeCompiler.lastResultReg;
        List<Integer> falseJumpPositions = new ArrayList<>();

        for (int i = 0; i < operators.size(); i++) {
            bytecodeCompiler.compileNode(operands.get(i + 1), -1, RuntimeContextType.SCALAR);
            int rightReg = bytecodeCompiler.lastResultReg;
            int comparisonReg = CompileBinaryOperatorHelper.compileBinaryOperatorSwitch(
                    bytecodeCompiler, operators.get(i), leftReg, rightReg, node.getIndex());
            bytecodeCompiler.emitAliasWithTarget(resultReg, comparisonReg);

            if (i + 1 < operators.size()) {
                bytecodeCompiler.emit(bytecodeCompiler.gotoIfFalseOpcode());
                bytecodeCompiler.emitReg(resultReg);
                falseJumpPositions.add(bytecodeCompiler.bytecodeSize);
                bytecodeCompiler.emitInt(0);
            }
            leftReg = rightReg;
        }

        int endPc = bytecodeCompiler.bytecodeSize;
        for (int patchPosition : falseJumpPositions) {
            bytecodeCompiler.patchIntOffset(patchPosition, endPc);
        }
        bytecodeCompiler.lastResultReg = resultReg;
    }

    private static boolean isDirectScalarLvalue(Node node) {
        if (node instanceof OperatorNode operator) {
            return operator.operator.equals("$");
        }
        if (node instanceof BinaryOperatorNode binary) {
            return switch (binary.operator) {
                case "[", "{" -> true;
                default -> false;
            };
        }
        return false;
    }

    private static void compileBinaryAsListOp(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        if (node.left instanceof IdentifierNode idNode) {
            String name = NameNormalizer.normalizeVariableName(idNode.name, bytecodeCompiler.getCurrentPackage());
            int fhReg = bytecodeCompiler.allocateRegister();
            int nameIdx = bytecodeCompiler.addToStringPool(name);
            bytecodeCompiler.emit(Opcodes.LOAD_GLOB);
            bytecodeCompiler.emitReg(fhReg);
            bytecodeCompiler.emit(nameIdx);
            bytecodeCompiler.lastResultReg = fhReg;
        } else {
            bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
        }
        int fhReg = bytecodeCompiler.lastResultReg;

        java.util.List<Integer> argRegs = new java.util.ArrayList<>();
        argRegs.add(fhReg);

        if (node.right instanceof ListNode argsList) {
            for (Node arg : argsList.elements) {
                bytecodeCompiler.compileNode(arg, -1, RuntimeContextType.LIST);
                argRegs.add(bytecodeCompiler.lastResultReg);
            }
        } else {
            bytecodeCompiler.compileNode(node.right, -1, RuntimeContextType.LIST);
            argRegs.add(bytecodeCompiler.lastResultReg);
        }

        int argsListReg = bytecodeCompiler.allocateRegister();
        bytecodeCompiler.emit(Opcodes.CREATE_LIST);
        bytecodeCompiler.emitReg(argsListReg);
        bytecodeCompiler.emit(argRegs.size());
        for (int argReg : argRegs) {
            bytecodeCompiler.emitReg(argReg);
        }

        int opcode = switch (node.operator) {
            case "binmode" -> Opcodes.BINMODE;
            case "seek" -> Opcodes.SEEK;
            case "eof" -> Opcodes.EOF_OP;
            case "close" -> Opcodes.CLOSE;
            case "fileno" -> Opcodes.FILENO;
            case "getc" -> Opcodes.GETC;
            case "printf" -> Opcodes.PRINTF;
            default -> throw new RuntimeException("Unknown operator: " + node.operator);
        };

        int rd = bytecodeCompiler.allocateOutputRegister();
        bytecodeCompiler.emit(opcode);
        bytecodeCompiler.emitReg(rd);
        bytecodeCompiler.emitReg(argsListReg);
        bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);

        bytecodeCompiler.lastResultReg = rd;
    }

    private static void compileTellBinaryOp(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
        int fhReg = bytecodeCompiler.lastResultReg;

        int rd = bytecodeCompiler.allocateOutputRegister();
        bytecodeCompiler.emit(Opcodes.TELL);
        bytecodeCompiler.emitReg(rd);
        bytecodeCompiler.emitReg(fhReg);

        bytecodeCompiler.lastResultReg = rd;
    }

    private static void compileJoinBinaryOp(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
        int separatorReg = bytecodeCompiler.lastResultReg;

        int listReg;
        if (node.right instanceof ListNode listNode) {
            java.util.List<Integer> argRegs = new java.util.ArrayList<>();
            for (Node arg : listNode.elements) {
                bytecodeCompiler.compileNode(arg, -1, RuntimeContextType.LIST);
                argRegs.add(bytecodeCompiler.lastResultReg);
            }
            listReg = bytecodeCompiler.allocateRegister();
            bytecodeCompiler.emit(Opcodes.CREATE_LIST);
            bytecodeCompiler.emitReg(listReg);
            bytecodeCompiler.emit(argRegs.size());
            for (int argReg : argRegs) {
                bytecodeCompiler.emitReg(argReg);
            }
        } else {
            bytecodeCompiler.compileNode(node.right, -1, RuntimeContextType.LIST);
            listReg = bytecodeCompiler.lastResultReg;
        }

        int rd = bytecodeCompiler.allocateOutputRegister();
        short joinOpcode = bytecodeCompiler.isNoOverloadingEnabled()
                ? Opcodes.JOIN_NO_OVERLOAD
                : node.operator.equals("join_interpolation")
                        ? Opcodes.JOIN_INTERPOLATION
                        : Opcodes.JOIN;
        bytecodeCompiler.emit(joinOpcode);
        bytecodeCompiler.emitReg(rd);
        bytecodeCompiler.emitReg(separatorReg);
        bytecodeCompiler.emitReg(listReg);

        bytecodeCompiler.lastResultReg = rd;
    }

    private static int callerLineCallSiteToken(BinaryOperatorNode node, int statementTokenIndex) {
        if (node.left instanceof OperatorNode operatorNode
                && operatorNode.operator.equals("&")
                && operatorNode.getAnnotation("parseTimeCodeRef") instanceof RuntimeScalar codeRef
                && codeRef.type == RuntimeScalarType.CODE
                && codeRef.value instanceof RuntimeCode code
                && ("@".equals(code.prototype)
                        || code.installedViaAnonGlobAssign && !code.explicitlyRenamed)
                && node.right != null) {
            ListNode args = ListNode.makeList(node.right);
            if (!args.elements.isEmpty()
                    && args.elements.getLast() instanceof SubroutineNode anonymous
                    && anonymous.name == null) {
                return anonymous.getIndex();
            }
        }
        // Match Perl's call-statement COP: anonymous code arguments do not
        // shift the line reported by caller() to the argument's line.
        return statementTokenIndex > 0 ? statementTokenIndex : expressionStartIndex(node);
    }

    private static int effectiveCallerLineToken(
            BytecodeCompiler bytecodeCompiler, Node node, int normalToken) {
        Object annotated = node.getAnnotation("callerLineTokenOverride");
        if (annotated instanceof Integer token && token > 0) {
            return token;
        }
        return bytecodeCompiler.callerLineTokenOverride > 0
                ? bytecodeCompiler.callerLineTokenOverride
                : normalToken;
    }

    private static int expressionStartIndex(BinaryOperatorNode node) {
        if (node.left != null && node.left.getIndex() > 0) {
            return node.left.getIndex();
        }
        return node.getIndex() > 0 ? node.getIndex() : -1;
    }

    private static int methodCallerLineCallSiteToken(BinaryOperatorNode node,
                                                     int statementTokenIndex) {
        // Perl's per-statement COP: a method call at the end of a multi-line chain
        // reports the statement's first line, not the closing `)->method` line.
        if (statementTokenIndex > 0) {
            return statementTokenIndex;
        }
        return node.left != null ? node.left.getIndex() : -1;
    }

    /**
     * Prototype processing wraps a scalar argument in {@code scalar}.  Preserve
     * caller's COP for an immediately invoked anonymous sub inside that wrapper.
     */
    private static Node unwrapScalarAnonymousInvocation(Node node) {
        if (node instanceof OperatorNode operator && "scalar".equals(operator.operator)) {
            return operator.operand;
        }
        return node;
    }

    private static int pseudoLineCallSiteToken(ErrorMessageUtil errorUtil, AbstractNode lineNode,
                                                Node followingArgument) {
        if (lineNode instanceof NumberNode number && errorUtil != null && followingArgument != null) {
            try {
                int pseudoLine = Integer.parseInt(number.value);
                int followingToken = followingArgument.getIndex();
                if (followingToken > 0
                        && errorUtil.getSourceLocationAccurate(followingToken).lineNumber() == pseudoLine) {
                    return followingToken;
                }
            } catch (NumberFormatException ignored) {
                // The parser only tags integer __LINE__ values, but retain a safe fallback.
            }
        }
        return sourceArgumentStart(lineNode);
    }

    private static void compilePrintSay(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        // print/say FILEHANDLE LIST
        bytecodeCompiler.compileNode(node.left, -1, bytecodeCompiler.currentCallContext);
        int filehandleReg = bytecodeCompiler.lastResultReg;
        bytecodeCompiler.compileNode(node.right, -1, RuntimeContextType.LIST);
        int contentReg = bytecodeCompiler.lastResultReg;
        int rd = bytecodeCompiler.allocateOutputRegister();
        if (node.operator.equals("say")) {
            bytecodeCompiler.emit(Opcodes.SAY);
            bytecodeCompiler.emitReg(contentReg);
            bytecodeCompiler.emitReg(filehandleReg);
            // SAY's existing opcode does not expose its result yet.
            bytecodeCompiler.emit(Opcodes.LOAD_INT);
            bytecodeCompiler.emitReg(rd);
            bytecodeCompiler.emitInt(1);
        } else {
            // PRINT can fail (including a tied handle returning false), so
            // preserve IOOperator.print's actual result for expression use.
            bytecodeCompiler.emitWithToken(Opcodes.PRINT_RESULT, node.getIndex());
            bytecodeCompiler.emitReg(rd);
            bytecodeCompiler.emitReg(contentReg);
            bytecodeCompiler.emitReg(filehandleReg);
        }
        bytecodeCompiler.lastResultReg = rd;
    }

    private static void compileSprintf(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        // sprintf $format, @args
        bytecodeCompiler.compileNode(node.left, -1, RuntimeContextType.SCALAR);
        int formatReg = bytecodeCompiler.lastResultReg;
        int argsListReg = bytecodeCompiler.allocateRegister();
        if (node.right instanceof ListNode argsList) {
            java.util.List<Integer> argRegs = new java.util.ArrayList<>();
            for (Node arg : argsList.elements) {
                bytecodeCompiler.compileNode(arg, -1, RuntimeContextType.LIST);
                argRegs.add(bytecodeCompiler.lastResultReg);
            }
            bytecodeCompiler.emit(Opcodes.CREATE_LIST);
            bytecodeCompiler.emitReg(argsListReg);
            bytecodeCompiler.emit(argRegs.size());
            for (int argReg : argRegs) {
                bytecodeCompiler.emitReg(argReg);
            }
        } else {
            int rightCtx = isArrayLikeNode(node.right) ? RuntimeContextType.LIST : bytecodeCompiler.currentCallContext;
            bytecodeCompiler.compileNode(node.right, -1, rightCtx);
            int argReg = bytecodeCompiler.lastResultReg;
            bytecodeCompiler.emit(Opcodes.CREATE_LIST);
            bytecodeCompiler.emitReg(argsListReg);
            bytecodeCompiler.emit(1);
            bytecodeCompiler.emitReg(argReg);
        }
        int rd = bytecodeCompiler.allocateOutputRegister();
        bytecodeCompiler.emit(bytecodeCompiler.isBytesEnabled() ? Opcodes.SPRINTF_BYTES : Opcodes.SPRINTF);
        bytecodeCompiler.emitReg(rd);
        bytecodeCompiler.emitReg(formatReg);
        bytecodeCompiler.emitReg(argsListReg);
        bytecodeCompiler.lastResultReg = rd;
    }

    private static int sourceArgumentStart(AbstractNode node) {
        Object annotated = node.getAnnotation("argumentStartIndex");
        return annotated instanceof Integer token && token > 0 ? token : node.getIndex();
    }

    private static boolean directCallIsLvalue(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node) {
        if (!(node.left instanceof OperatorNode operatorNode)
                || !operatorNode.operator.equals("&")) {
            return false;
        }
        return operatorNode.getBooleanAnnotation("directLvalueCall");
    }


    static boolean isArrayLikeNode(Node node) {
        if (node instanceof OperatorNode op) {
            String o = op.operator;
            if (o.equals("@") || o.equals("%")) return true;
            if (o.equals("unpack") || o.equals("split") || o.equals("sort") ||
                    o.equals("reverse") || o.equals("grep") || o.equals("map") ||
                    o.equals("keys") || o.equals("values") || o.equals("each")) return true;
        }
        if (node instanceof BinaryOperatorNode bin) {
            if (bin.operator.equals("(") || bin.operator.equals("()")) return true;
            // A hash/array slice is list-valued even though its outer node is
            // a subscript operator. Preserve it for smartmatch type dispatch.
            return (bin.operator.equals("{") || bin.operator.equals("["))
                    && bin.left instanceof OperatorNode sigil
                    && sigil.operator.equals("@");
        }
        return false;
    }
}
