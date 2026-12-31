package org.perlonjava.backend.bytecode;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

public class CompileBinaryOperatorHelper {
    /**
     * Helper method to compile binary operator switch statement.
     * Extracted from visit(BinaryOperatorNode) to reduce method size.
     * Handles the giant switch statement for all binary operators.
     *
     * @param bytecodeCompiler
     * @param operator         The binary operator string
     * @param rs1              Left operand register
     * @param rs2              Right operand register
     * @param tokenIndex       Token index for error reporting
     * @return Result register containing the operation result
     */
    public static int compileBinaryOperatorSwitch(BytecodeCompiler bytecodeCompiler, String operator, int rs1, int rs2, int tokenIndex) {
        return compileBinaryOperatorSwitch(bytecodeCompiler, operator, rs1, rs2, tokenIndex, false);
    }

    public static int compileBinaryOperatorSwitch(BytecodeCompiler bytecodeCompiler, String operator, int rs1, int rs2, int tokenIndex, boolean shareCallerArgs) {
        return compileBinaryOperatorSwitch(bytecodeCompiler, operator, rs1, rs2, tokenIndex, shareCallerArgs, null);
    }

    public static int compileBinaryOperatorSwitch(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node, int rs1, int rs2, int tokenIndex) {
        emitSplitDebug(node, bytecodeCompiler);
        return compileBinaryOperatorSwitch(bytecodeCompiler, node.operator, rs1, rs2, tokenIndex, false,
                integerOverride(node), node.operator.equals("blessClassInstance"),
                node.getBooleanAnnotation("implicitArgvReadline"), node.getIndex());
    }

    public static int compileBinaryOperatorSwitch(BytecodeCompiler bytecodeCompiler, BinaryOperatorNode node, int rs1, int rs2, int tokenIndex, boolean shareCallerArgs) {
        emitSplitDebug(node, bytecodeCompiler);
        return compileBinaryOperatorSwitch(bytecodeCompiler, node.operator, rs1, rs2, tokenIndex, shareCallerArgs,
                integerOverride(node), node.operator.equals("blessClassInstance"),
                node.getBooleanAnnotation("implicitArgvReadline"), node.getIndex());
    }

    private static void emitSplitDebug(BinaryOperatorNode node, BytecodeCompiler compiler) {
        if (!"split".equals(node.operator)
                || !compiler.symbolTable.isStrictOptionEnabled(org.perlonjava.runtime.perlmodule.Strict.HINT_RE_DEBUG)) {
            return;
        }
        String extflags = splitDebugExtflags(node);
        if (extflags != null) System.err.println("r->extflags: " + extflags);
    }

    private static String splitDebugExtflags(BinaryOperatorNode node) {
        if (node.left == null || node.left instanceof StringNode
                || node.left instanceof BinaryOperatorNode binary && ".".equals(binary.operator)) {
            return "SKIPWHITE WHITE";
        }
        if (!(node.left instanceof OperatorNode regex) || !"quoteRegex".equals(regex.operator)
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
        return "NULL";
    }

    private static Boolean integerOverride(BinaryOperatorNode node) {
        Object useInteger = node.getAnnotation("useInteger");
        return useInteger instanceof Boolean value ? value : null;
    }

    private static boolean isIntegerEnabled(BytecodeCompiler bytecodeCompiler, Boolean useIntegerOverride) {
        return useIntegerOverride != null ? useIntegerOverride : bytecodeCompiler.isIntegerEnabled();
    }

    private static int compileBinaryOperatorSwitch(BytecodeCompiler bytecodeCompiler, String operator, int rs1, int rs2, int tokenIndex, boolean shareCallerArgs, Boolean useIntegerOverride) {
        return compileBinaryOperatorSwitch(bytecodeCompiler, operator, rs1, rs2, tokenIndex, shareCallerArgs,
                useIntegerOverride, false);
    }

    /** Compile a range where a subroutine's list/scalar context may be dynamic. */
    public static int compileRangeOrFlipFlop(BytecodeCompiler bytecodeCompiler, String operator,
            int rs1, int rs2, int tokenIndex, int context,
            boolean leftIsLineNumberEndpoint, boolean rightIsLineNumberEndpoint,
            boolean warnUninitialized) {
        if (RuntimeContextType.isListLike(context)) {
            return compileBinaryOperatorSwitch(bytecodeCompiler, "..", rs1, rs2, tokenIndex);
        }

        int rd = bytecodeCompiler.allocateOutputRegister();
        int flipFlopId = org.perlonjava.runtime.operators.ScalarFlipFlopOperator.allocateId();
        org.perlonjava.runtime.operators.ScalarFlipFlopOperator.flipFlops().putIfAbsent(
                flipFlopId, new org.perlonjava.runtime.operators.ScalarFlipFlopOperator(operator.equals("...")));
        bytecodeCompiler.emit(context == RuntimeContextType.RUNTIME
                ? Opcodes.RUNTIME_RANGE_OR_FLIP_FLOP : Opcodes.FLIP_FLOP);
        bytecodeCompiler.emitReg(rd);
        bytecodeCompiler.emit(flipFlopId);
        bytecodeCompiler.emitReg(rs1);
        bytecodeCompiler.emitReg(rs2);
        bytecodeCompiler.emit(leftIsLineNumberEndpoint ? 1 : 0);
        bytecodeCompiler.emit(rightIsLineNumberEndpoint ? 1 : 0);
        bytecodeCompiler.emit(warnUninitialized ? 1 : 0);
        return rd;
    }

    private static int compileBinaryOperatorSwitch(BytecodeCompiler bytecodeCompiler, String operator, int rs1, int rs2, int tokenIndex, boolean shareCallerArgs, Boolean useIntegerOverride, boolean classConstructionBless) {
        return compileBinaryOperatorSwitch(bytecodeCompiler, operator, rs1, rs2, tokenIndex,
                shareCallerArgs, useIntegerOverride, classConstructionBless, false, -1);
    }

    private static int compileBinaryOperatorSwitch(BytecodeCompiler bytecodeCompiler, String operator, int rs1, int rs2, int tokenIndex, boolean shareCallerArgs, Boolean useIntegerOverride, boolean classConstructionBless, boolean implicitArgvReadline, int operationToken) {
        // Allocate result register
        int rd = bytecodeCompiler.allocateOutputRegister();

        // Emit opcode based on operator
        boolean noOverload = bytecodeCompiler.isNoOverloadingEnabled();
        boolean useInteger = isIntegerEnabled(bytecodeCompiler, useIntegerOverride);
        switch (operator) {
            case "+" -> {
                boolean warnUninit = bytecodeCompiler.isUninitializedWarningsEnabled();
                bytecodeCompiler.emit(useInteger ? (warnUninit ? Opcodes.INTEGER_ADD_WARN : Opcodes.INTEGER_ADD)
                        : noOverload ? Opcodes.ADD_NO_OVERLOAD
                        : (warnUninit ? Opcodes.ADD_SCALAR_WARN : Opcodes.ADD_SCALAR));
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "-" -> {
                boolean warnUninit = bytecodeCompiler.isUninitializedWarningsEnabled();
                bytecodeCompiler.emit(useInteger ? (warnUninit ? Opcodes.INTEGER_SUBTRACT_WARN : Opcodes.INTEGER_SUBTRACT)
                        : noOverload ? Opcodes.SUB_NO_OVERLOAD
                        : (warnUninit ? Opcodes.SUB_SCALAR_WARN : Opcodes.SUB_SCALAR));
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "*" -> {
                boolean warnUninit = bytecodeCompiler.isUninitializedWarningsEnabled();
                bytecodeCompiler.emit(useInteger ? (warnUninit ? Opcodes.INTEGER_MULTIPLY_WARN : Opcodes.INTEGER_MULTIPLY)
                        : noOverload ? Opcodes.MUL_NO_OVERLOAD
                        : (warnUninit ? Opcodes.MUL_SCALAR_WARN : Opcodes.MUL_SCALAR));
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "%" -> {
                bytecodeCompiler.emit(noOverload ? Opcodes.MOD_NO_OVERLOAD
                        : useInteger ? Opcodes.INTEGER_MOD
                        : (bytecodeCompiler.isUninitializedWarningsEnabled()
                            ? Opcodes.MOD_SCALAR_WARN : Opcodes.MOD_SCALAR));
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "/" -> {
                // Division can throw before the enclosing statement completes.
                // Pin the opcode itself to the operator token so an interpreter
                // eval catch formats $@ from the failing #line-mapped operation,
                // rather than from the catch/resume statement that follows it.
                bytecodeCompiler.emitWithToken(noOverload ? Opcodes.DIV_NO_OVERLOAD
                        : useInteger ? Opcodes.INTEGER_DIV
                        : (bytecodeCompiler.isUninitializedWarningsEnabled()
                            ? Opcodes.DIV_SCALAR_WARN : Opcodes.DIV_SCALAR), tokenIndex);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "**" -> {
                bytecodeCompiler.emit(noOverload ? Opcodes.POW_NO_OVERLOAD
                        : (bytecodeCompiler.isUninitializedWarningsEnabled()
                            ? Opcodes.POW_SCALAR_WARN : Opcodes.POW_SCALAR));
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "." -> {
                bytecodeCompiler.emit(noOverload ? Opcodes.CONCAT_NO_OVERLOAD : Opcodes.CONCAT);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "x" -> {
                bytecodeCompiler.emit(Opcodes.REPEAT);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
            }
            case "<=>" -> {
                bytecodeCompiler.emit(Opcodes.COMPARE_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "cmp" -> {
                bytecodeCompiler.emit(Opcodes.COMPARE_STR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "bless", "blessClassInstance" -> {
                // bless $ref, "Package" or bless $ref (defaults to current package)
                // rs1 = reference to bless
                // rs2 = package name (or undef for current package)
                bytecodeCompiler.emit(classConstructionBless ? Opcodes.BLESS_CLASS_INSTANCE : Opcodes.BLESS);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "isa" -> {
                // $obj isa "Package" - check if object is instance of package
                // rs1 = object/reference
                // rs2 = package name
                bytecodeCompiler.emit(Opcodes.ISA);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "~~" -> {
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_SMARTMATCH : Opcodes.SMARTMATCH);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "==" -> {
                bytecodeCompiler.emit(Opcodes.EQ_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "<" -> {
                bytecodeCompiler.emit(Opcodes.LT_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case ">" -> {
                bytecodeCompiler.emit(Opcodes.GT_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "<=" -> {
                bytecodeCompiler.emit(Opcodes.LE_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case ">=" -> {
                bytecodeCompiler.emit(Opcodes.GE_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "!=" -> {
                bytecodeCompiler.emit(Opcodes.NE_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "eq" -> {
                // String equality: $a eq $b
                bytecodeCompiler.emit(Opcodes.EQ_STR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "ne" -> {
                // String inequality: $a ne $b
                bytecodeCompiler.emit(Opcodes.NE_STR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "equ" -> {
                bytecodeCompiler.emit(Opcodes.EQU_STR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "neu" -> {
                bytecodeCompiler.emit(Opcodes.NEU_STR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "===" -> {
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_STRICT_EQ_NUM : Opcodes.STRICT_EQ_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "!==" -> {
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_STRICT_NE_NUM : Opcodes.STRICT_NE_NUM);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "lt", "gt", "le", "ge" -> {
                // Use the operator-specific runtime entry point so interpreter
                // execution honors overloads such as a right-hand object's
                // (ge method. COMPARE_STR via cmp loses that dispatch.
                short opcode = switch (operator) {
                    case "lt" -> Opcodes.LT;
                    case "gt" -> Opcodes.GT;
                    case "le" -> Opcodes.LE;
                    case "ge" -> Opcodes.GE;
                    default -> throw new IllegalStateException("Unexpected string comparison: " + operator);
                };
                bytecodeCompiler.emit(opcode);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "(", "()" -> {
                // Apply operator: $coderef->(args) or &subname(args) or foo(args)
                // left (rs1) = code reference (RuntimeScalar containing RuntimeCode or SubroutineNode)
                // right (rs2) = arguments (should be RuntimeList from ListNode)

                // Note: rs2 should contain a RuntimeList (from visiting the ListNode)
                // We need to convert it to RuntimeArray for the CALL_SUB opcode

                // For now, rs2 is a RuntimeList - we'll pass it directly and let
                // BytecodeInterpreter convert it to RuntimeArray

                // Emit CALL_SUB: rd = coderef.apply(args, context)
                // Use CALL_SUB_SHARE_ARGS for &func (no parens) to share caller's @_
                // emitWithToken records tokenIndex in pcToTokenIndex so caller() sees the
                // call-site line (tokenIndex was set to node.left.getIndex() by the caller).
                bytecodeCompiler.recordCallOperationToken(operationToken);
                bytecodeCompiler.emitWithToken(
                        shareCallerArgs ? Opcodes.CALL_SUB_SHARE_ARGS : Opcodes.CALL_SUB,
                        tokenIndex);
                bytecodeCompiler.emitReg(rd);  // Result register
                bytecodeCompiler.emitReg(rs1); // Code reference register
                bytecodeCompiler.emitReg(rs2); // Arguments register (RuntimeList to be converted to RuntimeArray)
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext); // Use current calling context

                // Note: CALL_SUB may return RuntimeControlFlowList
                // The interpreter will handle control flow propagation
            }
            case ".." -> {
                // Range operator: start..end
                // Create a PerlRange object which can be iterated or converted to a list

                // Optimization: if both operands are constant numbers, create range at compile time
                // (This optimization would need access to the original nodes, which we don't have here)
                // So we always use runtime range creation

                // Runtime range creation using RANGE opcode
                // rs1 and rs2 already contain the start and end values
                bytecodeCompiler.emit(Opcodes.RANGE);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "map" -> {
                // Map operator: map { block } list
                // rs1 = closure (SubroutineNode compiled to code reference)
                // rs2 = list expression

                // Emit MAP opcode
                bytecodeCompiler.emit(Opcodes.MAP);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs2);       // List register
                bytecodeCompiler.emitReg(rs1);       // Closure register
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
            }
            case "grep" -> {
                // Grep operator: grep { block } list
                // rs1 = closure (SubroutineNode compiled to code reference)
                // rs2 = list expression

                // Emit GREP opcode
                bytecodeCompiler.emit(Opcodes.GREP);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs2);       // List register
                bytecodeCompiler.emitReg(rs1);       // Closure register
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);  // Use current context
            }
            case "all", "any" -> {
                bytecodeCompiler.emit(operator.equals("all") ? Opcodes.ALL : Opcodes.ANY);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs2);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
            }
            case "sort" -> {
                // Sort operator: sort { block } list
                // rs1 = closure (SubroutineNode compiled to code reference)
                // rs2 = list expression

                // Perl evaluates the input expression but returns undef and
                // does not invoke the comparator when sort is used in scalar
                // context.  In particular, the result must not remain a
                // RuntimeList for a surrounding scalar unary operator.
                if (bytecodeCompiler.currentCallContext == RuntimeContextType.SCALAR) {
                    bytecodeCompiler.emit(Opcodes.LOAD_UNDEF);
                    bytecodeCompiler.emitReg(rd);
                } else {
                    bytecodeCompiler.emit(Opcodes.SORT);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(rs2);       // List register
                    bytecodeCompiler.emitReg(rs1);       // Closure register
                    bytecodeCompiler.emitInt(bytecodeCompiler.addToStringPool(bytecodeCompiler.getCurrentPackage()));  // Package name for sort
                    bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
                }
            }
            case "split" -> {
                // Split operator: split pattern, string
                // rs1 = pattern (string or regex)
                // rs2 = list containing string to split (and optional limit)

                // Emit direct opcode SPLIT with the actual call context —
                // scalar context must return the element count, list
                // context the actual elements. Hardcoding LIST here
                // caused `$cnt = split(...)` to return the last element
                // (via scalar-of-list fallback) instead of the count.
                bytecodeCompiler.emit(Opcodes.SPLIT);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);  // Pattern register
                bytecodeCompiler.emitReg(rs2);  // Args register
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
                bytecodeCompiler.emit(bytecodeCompiler.symbolTable != null
                        && bytecodeCompiler.symbolTable.isFeatureCategoryEnabled("unicode_strings") ? 1 : 0);
                bytecodeCompiler.emit(bytecodeCompiler.isBytesEnabled() ? 1 : 0);
            }
            case "[" -> {
                // Array element access: $a[10] means get element 10 from array @a
                // Array slice: @a[1,2,3] or @a[1..3] means get multiple elements
                // Also handles multidimensional: $a[0][1] means $a[0]->[1]
                // This case should NOT be reached because array access is handled specially before this switch
                bytecodeCompiler.throwCompilerException("Array access [ should be handled before switch", tokenIndex);
            }
            case "{" -> {
                // Hash element access: $h{key} means get element 'key' from hash %h
                // Hash slice access: @h{keys} returns multiple values as array
                // This case should NOT be reached because hash access is handled specially before this switch
                bytecodeCompiler.throwCompilerException("Hash access { should be handled before switch", tokenIndex);
            }
            case "push" -> {
                // This should NOT be reached because push is handled specially before this switch
                bytecodeCompiler.throwCompilerException("push should be handled before switch", tokenIndex);
            }
            case "unshift" -> {
                // This should NOT be reached because unshift is handled specially before this switch
                bytecodeCompiler.throwCompilerException("unshift should be handled before switch", tokenIndex);
            }
            case "+=" -> {
                // This should NOT be reached because += is handled specially before this switch
                bytecodeCompiler.throwCompilerException("+= should be handled before switch", tokenIndex);
            }
            case "-=", "*=", "/=", "%=", ".=" -> {
                // This should NOT be reached because compound assignments are handled specially before this switch
                bytecodeCompiler.throwCompilerException(operator + " should be handled before switch", tokenIndex);
            }
            case "readline" -> {
                // <$fh> - read line from filehandle
                // rs1 = filehandle (or undef for ARGV)
                // rs2 = unused (ListNode)
                bytecodeCompiler.emit(Opcodes.READLINE);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext
                        | (implicitArgvReadline ? 0x100 : 0));
            }
            case "=~" -> {
                // $string =~ /pattern/ - regex match
                // rs1 = string to match against
                // rs2 = compiled regex pattern
                bytecodeCompiler.emit(Opcodes.MATCH_REGEX);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
                bytecodeCompiler.emit(0);
                bytecodeCompiler.emit(-1);
            }
            case "!~" -> {
                // $string !~ /pattern/ - negated regex match
                // rs1 = string to match against
                // rs2 = compiled regex pattern
                bytecodeCompiler.emit(Opcodes.MATCH_REGEX_NOT);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
            }
            case "&" -> {
                // Numeric bitwise AND (default): rs1 & rs2
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_BITWISE_AND : Opcodes.BITWISE_AND_BINARY);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "binary&" -> {
                // Numeric bitwise AND (use feature "bitwise"): always numeric
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_BITWISE_AND : Opcodes.BINARY_AND);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "|" -> {
                // Numeric bitwise OR (default): rs1 | rs2
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_BITWISE_OR : Opcodes.BITWISE_OR_BINARY);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "binary|" -> {
                // Numeric bitwise OR (use feature "bitwise"): always numeric
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_BITWISE_OR : Opcodes.BINARY_OR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "^" -> {
                // Numeric bitwise XOR (default): rs1 ^ rs2
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_BITWISE_XOR : Opcodes.BITWISE_XOR_BINARY);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "binary^" -> {
                // Numeric bitwise XOR (use feature "bitwise"): always numeric
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_BITWISE_XOR : Opcodes.BINARY_XOR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "&." -> {
                // String bitwise AND: rs1 &. rs2
                bytecodeCompiler.emit(Opcodes.STRING_BITWISE_AND);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "|." -> {
                // String bitwise OR: rs1 |. rs2
                bytecodeCompiler.emit(Opcodes.STRING_BITWISE_OR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "^." -> {
                // String bitwise XOR: rs1 ^. rs2
                bytecodeCompiler.emit(Opcodes.STRING_BITWISE_XOR);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "<<" -> {
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_LEFT_SHIFT : Opcodes.LEFT_SHIFT);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case ">>" -> {
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_RIGHT_SHIFT : Opcodes.RIGHT_SHIFT);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "xor", "^^" -> {
                bytecodeCompiler.emit(Opcodes.XOR_LOGICAL);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
            }
            case "..." -> {
                // Flip-flop operator (.. and ...) - per-call-site state via unique ID
                // Numeric ranges are selected by the caller when list context is known.
                int flipFlopId = org.perlonjava.runtime.operators.ScalarFlipFlopOperator.allocateId();
                org.perlonjava.runtime.operators.ScalarFlipFlopOperator op =
                        new org.perlonjava.runtime.operators.ScalarFlipFlopOperator(operator.equals("..."));
                org.perlonjava.runtime.operators.ScalarFlipFlopOperator.flipFlops().putIfAbsent(flipFlopId, op);
                bytecodeCompiler.emit(Opcodes.FLIP_FLOP);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emit(flipFlopId);
                bytecodeCompiler.emitReg(rs1);
                bytecodeCompiler.emitReg(rs2);
                bytecodeCompiler.emit(0);
                bytecodeCompiler.emit(0);
            }
            default -> bytecodeCompiler.throwCompilerException("Unsupported operator: " + operator, tokenIndex);
        }

        return rd;
    }
}
