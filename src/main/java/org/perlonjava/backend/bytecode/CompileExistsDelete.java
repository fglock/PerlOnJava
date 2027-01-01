package org.perlonjava.backend.bytecode;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

import java.util.ArrayList;
import java.util.List;

public class CompileExistsDelete {

    // Perl permits a leading unary plus to disambiguate a dereference target
    // passed to exists/delete. It does not turn the element access into a
    // value expression for these operators.
    private static Node unwrapUnaryPlus(Node arg) {
        if (arg instanceof OperatorNode operator && operator.operator.equals("+")) {
            return operator.operand;
        }
        return arg;
    }

    public static void visitExists(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode list) || list.elements.isEmpty()) {
            bc.throwCompilerException("exists requires an argument");
            return;
        }
        Node arg = unwrapUnaryPlus(list.elements.get(0));
        if (arg instanceof OperatorNode ampersand
                && ampersand.operator.equals("&")
                && ampersand.operand instanceof IdentifierNode identifier) {
            int nameReg = bc.allocateRegister();
            int nameIdx = bc.addToStringPool(identifier.name);
            bc.emit(Opcodes.LOAD_STRING);
            bc.emitReg(nameReg);
            bc.emit(nameIdx);
            int packageIdx = bc.addToStringPool(bc.getCurrentPackage());
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.EXISTS_CODE_DYNAMIC);
            bc.emitReg(rd);
            bc.emitReg(nameReg);
            bc.emit(packageIdx);
            bc.lastResultReg = rd;
            return;
        }
        // exists &$name is a symbolic CODE-slot probe, not a CODE-reference
        // dereference.  In particular it remains legal under strict refs and
        // must not evaluate a string name as a subroutine reference first.
        if (arg instanceof OperatorNode ampersand
                && ampersand.operator.equals("&")
                && ampersand.operand instanceof IdentifierNode idNode) {
            // A static exists(&name) probe must observe the live stash slot.
            // Compiling &name as an ordinary CODE value captures the CV seen
            // while compiling the file; that CV can differ from a runtime
            // typeglob assignment or a fresh interpreter symbol table.
            String subName = NameNormalizer.normalizeVariableName(
                    idNode.name, bc.getCurrentPackage());
            int nameReg = bc.allocateRegister();
            int nameIdx = bc.addToConstantPool(new RuntimeScalar(subName));
            bc.emit(Opcodes.LOAD_CONST);
            bc.emitReg(nameReg);
            bc.emit(nameIdx);
            int packageIdx = bc.addToStringPool(bc.getCurrentPackage());
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.EXISTS_CODE_DYNAMIC);
            bc.emitReg(rd);
            bc.emitReg(nameReg);
            bc.emit(packageIdx);
            bc.lastResultReg = rd;
            return;
        }
        if (arg instanceof OperatorNode ampersand
                && ampersand.operator.equals("&")) {
            bc.compileNode(ampersand.operand, -1, RuntimeContextType.SCALAR);
            int nameReg = bc.lastResultReg;
            int packageIdx = bc.addToStringPool(bc.getCurrentPackage());
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.EXISTS_CODE_DYNAMIC);
            bc.emitReg(rd);
            bc.emitReg(nameReg);
            bc.emit(packageIdx);
            bc.lastResultReg = rd;
            return;
        }
        if (arg instanceof BinaryOperatorNode binOp) {
            switch (binOp.operator) {
                case "{" -> visitExistsHash(bc, node, binOp);
                case "[" -> visitExistsArray(bc, node, binOp);
                case "->" -> visitExistsArrow(bc, node, binOp);
                default -> visitExistsGeneric(bc, arg);
            }
        } else {
            visitExistsGeneric(bc, arg);
        }
    }

    private static void visitExistsHash(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode hashAccess) {
        int hashReg;
        if (hashAccess.left instanceof BinaryOperatorNode) {
            compileExistsChainValue(bc, hashAccess.left, node.getIndex());
            hashReg = derefHash(bc, bc.lastResultReg, node.getIndex());
        } else {
            hashReg = resolveHashFromBinaryOp(bc, hashAccess, node.getIndex());
        }
        int keyReg = compileHashKey(bc, hashAccess.right);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.HASH_EXISTS);
        bc.emitReg(rd);
        bc.emitReg(hashReg);
        bc.emitReg(keyReg);
        bc.lastResultReg = rd;
    }

    private static void visitExistsArray(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrayAccess) {
        int arrayReg;
        if (arrayAccess.left instanceof BinaryOperatorNode binLeft
                && (binLeft.operator.equals("->") || binLeft.operator.equals("[")
                || binLeft.operator.equals("{"))) {
            bc.compileNode(arrayAccess.left, -1, RuntimeContextType.SCALAR);
            int refReg = bc.lastResultReg;
            arrayReg = derefArray(bc, refReg, node.getIndex());
        } else {
            arrayReg = compileArrayForExistsDelete(bc, arrayAccess);
        }
        if (arrayReg < 0) return;
        int indexReg = compileArrayIndex(bc, arrayAccess);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.ARRAY_EXISTS);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.emitReg(indexReg);
        bc.lastResultReg = rd;
    }

    private static void visitExistsArrow(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrowAccess) {
        if (arrowAccess.right instanceof HashLiteralNode) {
            compileExistsChainValue(bc, arrowAccess.left, node.getIndex());
            int refReg = bc.lastResultReg;
            int hashReg = derefHash(bc, refReg, node.getIndex());
            int keyReg = compileHashKey(bc, arrowAccess.right);
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.HASH_EXISTS);
            bc.emitReg(rd);
            bc.emitReg(hashReg);
            bc.emitReg(keyReg);
            bc.lastResultReg = rd;
        } else if (arrowAccess.right instanceof ArrayLiteralNode indexNode) {
            bc.compileNode(arrowAccess.left, -1, RuntimeContextType.SCALAR);
            int refReg = bc.lastResultReg;
            int arrayReg = derefArray(bc, refReg, node.getIndex());
            if (indexNode.elements.isEmpty()) {
                bc.throwCompilerException("Array index required for exists");
                return;
            }
            // Compile index in SCALAR context
            bc.compileNode(indexNode.elements.get(0), -1, RuntimeContextType.SCALAR);
            int indexReg = bc.lastResultReg;
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.ARRAY_EXISTS);
            bc.emitReg(rd);
            bc.emitReg(arrayReg);
            bc.emitReg(indexReg);
            bc.lastResultReg = rd;
        } else {
            visitExistsGeneric(bc, arrowAccess);
        }
    }

    private static void compileExistsChainValue(BytecodeCompiler bc, Node expression, int tokenIndex) {
        if (expression instanceof BinaryOperatorNode access
                && (access.operator.equals("->") || access.operator.equals("{"))
                && access.right instanceof HashLiteralNode) {
            int hashReg;
            if (access.operator.equals("{")
                    && !(access.left instanceof BinaryOperatorNode)) {
                hashReg = resolveHashFromBinaryOp(bc, access, tokenIndex);
            } else {
                compileExistsChainValue(bc, access.left, tokenIndex);
                hashReg = derefHash(bc, bc.lastResultReg, tokenIndex);
            }
            int keyReg = compileHashKey(bc, access.right);
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.HASH_GET_FOR_EXISTS);
            bc.emitReg(rd);
            bc.emitReg(hashReg);
            bc.emitReg(keyReg);
            bc.lastResultReg = rd;
            return;
        }
        bc.compileNode(expression, -1, RuntimeContextType.SCALAR);
    }

    private static void visitExistsGeneric(BytecodeCompiler bc, Node arg) {
        arg.accept(bc);
        int argReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.EXISTS);
        bc.emitReg(rd);
        bc.emitReg(argReg);
        bc.lastResultReg = rd;
    }

    public static void visitDelete(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode list) || list.elements.isEmpty()) {
            bc.throwCompilerException("delete requires an argument");
            return;
        }
        Node arg = unwrapUnaryPlus(list.elements.get(0));
        if (arg instanceof BinaryOperatorNode binOp) {
            switch (binOp.operator) {
                case "{" -> visitDeleteHash(bc, node, binOp);
                case "[" -> visitDeleteArray(bc, node, binOp);
                case "->" -> visitDeleteArrow(bc, node, binOp);
                default -> visitDeleteGeneric(bc, arg);
            }
        } else {
            visitDeleteGeneric(bc, arg);
        }
    }

    private static void visitDeleteHash(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode hashAccess) {
        if (hashAccess.left instanceof OperatorNode leftOp && leftOp.operator.equals("@")) {
            visitDeleteHashSlice(bc, node, hashAccess, leftOp);
            return;
        }
        if (hashAccess.left instanceof OperatorNode leftOp && leftOp.operator.equals("%")) {
            visitDeleteHashKVSlice(bc, node, hashAccess, leftOp);
            return;
        }
        int hashReg;
        if (hashAccess.left instanceof BinaryOperatorNode) {
            compileDeleteChainValue(bc, hashAccess.left, node.getIndex());
            hashReg = derefHash(bc, bc.lastResultReg, node.getIndex());
        } else {
            hashReg = resolveHashFromBinaryOp(bc, hashAccess, node.getIndex());
        }
        int keyReg = compileHashKey(bc, hashAccess.right);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.HASH_DELETE);
        bc.emitReg(rd);
        bc.emitReg(hashReg);
        bc.emitReg(keyReg);
        bc.emit(bc.currentCallContext == RuntimeContextType.RUNTIME ? -1 : bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteHashSlice(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode hashAccess, OperatorNode leftOp) {
        int hashReg = resolveHashSliceTarget(bc, node, leftOp, "Hash slice delete requires identifier or reference");
        if (hashReg < 0) return;
        if (!(hashAccess.right instanceof HashLiteralNode keysNode)) {
            bc.throwCompilerException("Hash slice delete requires HashLiteralNode");
            return;
        }
        List<Integer> keyRegs = new ArrayList<>();
        for (Node keyElement : keysNode.elements) {
            if (keyElement instanceof IdentifierNode keyId) {
                int keyReg = bc.allocateRegister();
                int keyIdx = bc.addToStringPool(keyId.name);
                bc.emit(Opcodes.LOAD_STRING);
                bc.emitReg(keyReg);
                bc.emit(keyIdx);
                keyRegs.add(keyReg);
            } else {
                // Compile key in LIST context so @array / @$arrayref expand as slice keys.
                bc.compileNode(keyElement, -1, RuntimeContextType.LIST);
                keyRegs.add(bc.lastResultReg);
            }
        }
        int keysListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(keysListReg);
        bc.emit(keyRegs.size());
        for (int keyReg : keyRegs) {
            bc.emitReg(keyReg);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.HASH_SLICE_DELETE);
        bc.emitReg(rd);
        bc.emitReg(hashReg);
        bc.emitReg(keysListReg);
        bc.emit(bc.currentCallContext == RuntimeContextType.RUNTIME ? -1 : bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteHashKVSlice(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode hashAccess, OperatorNode leftOp) {
        int hashReg = resolveHashSliceTarget(bc, node, leftOp, "Hash kv-slice delete requires identifier or reference");
        if (hashReg < 0) return;
        if (!(hashAccess.right instanceof HashLiteralNode keysNode)) {
            bc.throwCompilerException("Hash kv-slice delete requires HashLiteralNode");
            return;
        }
        List<Integer> keyRegs = new ArrayList<>();
        for (Node keyElement : keysNode.elements) {
            if (keyElement instanceof IdentifierNode keyId) {
                int keyReg = bc.allocateRegister();
                int keyIdx = bc.addToStringPool(keyId.name);
                bc.emit(Opcodes.LOAD_STRING);
                bc.emitReg(keyReg);
                bc.emit(keyIdx);
                keyRegs.add(keyReg);
            } else {
                // Compile key in LIST context so @array / @$arrayref expand as slice keys.
                bc.compileNode(keyElement, -1, RuntimeContextType.LIST);
                keyRegs.add(bc.lastResultReg);
            }
        }
        int keysListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(keysListReg);
        bc.emit(keyRegs.size());
        for (int keyReg : keyRegs) {
            bc.emitReg(keyReg);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.HASH_KV_SLICE_DELETE);
        bc.emitReg(rd);
        bc.emitReg(hashReg);
        bc.emitReg(keysListReg);
        bc.emit(bc.currentCallContext == RuntimeContextType.RUNTIME ? -1 : bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteArray(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrayAccess) {
        if (arrayAccess.left instanceof OperatorNode leftOp && leftOp.operator.equals("@")) {
            visitDeleteArraySlice(bc, node, arrayAccess, leftOp);
            return;
        }
        if (arrayAccess.left instanceof OperatorNode leftOp && leftOp.operator.equals("%")) {
            visitDeleteArrayKVSlice(bc, node, arrayAccess, leftOp);
            return;
        }
        // Perl allows chains like $f->[W][0] where the arrow is elided between
        // consecutive subscripts. At the parser level that yields an outer "["
        // whose left is itself a "->" or another "[" (or any scalar expression
        // producing an array reference). Treat this as a postfix deref: compile
        // the left as a scalar, deref to an array, then index.
        boolean leftIsArrayRefExpr =
                arrayAccess.left instanceof BinaryOperatorNode binLeft
                        && (binLeft.operator.equals("->") || binLeft.operator.equals("[")
                                || binLeft.operator.equals("{"));
        if (leftIsArrayRefExpr) {
            bc.compileNode(arrayAccess.left, -1, RuntimeContextType.SCALAR);
            int refReg = bc.lastResultReg;
            int arrayReg = derefArray(bc, refReg, node.getIndex());
            int indexReg = compileArrayIndex(bc, arrayAccess);
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.ARRAY_DELETE);
            bc.emitReg(rd);
            bc.emitReg(arrayReg);
            bc.emitReg(indexReg);
            bc.lastResultReg = rd;
            return;
        }
        int arrayReg = compileArrayForExistsDelete(bc, arrayAccess);
        int indexReg = compileArrayIndex(bc, arrayAccess);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.ARRAY_DELETE);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.emitReg(indexReg);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteArraySlice(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrayAccess, OperatorNode leftOp) {
        int arrayReg = resolveArraySliceTarget(bc, node, leftOp, "Array slice delete requires identifier or reference");
        if (arrayReg < 0) return;
        if (!(arrayAccess.right instanceof ArrayLiteralNode indicesNode)) {
            bc.throwCompilerException("Array slice delete requires ArrayLiteralNode");
            return;
        }
        List<Integer> indexRegs = new ArrayList<>();
        for (Node indexElement : indicesNode.elements) {
            // Compile index in LIST context so @array / @$arrayref expand as slice indices.
            bc.compileNode(indexElement, -1, RuntimeContextType.LIST);
            indexRegs.add(bc.lastResultReg);
        }
        int indicesListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(indicesListReg);
        bc.emit(indexRegs.size());
        for (int indexReg : indexRegs) {
            bc.emitReg(indexReg);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.ARRAY_SLICE_DELETE);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.emitReg(indicesListReg);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteArrayKVSlice(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrayAccess, OperatorNode leftOp) {
        int arrayReg = resolveArraySliceTarget(bc, node, leftOp, "Array kv-slice delete requires identifier or reference");
        if (arrayReg < 0) return;
        if (!(arrayAccess.right instanceof ArrayLiteralNode indicesNode)) {
            bc.throwCompilerException("Array kv-slice delete requires ArrayLiteralNode");
            return;
        }
        List<Integer> indexRegs = new ArrayList<>();
        for (Node indexElement : indicesNode.elements) {
            // Compile index in LIST context so @array / @$arrayref expand as slice indices.
            bc.compileNode(indexElement, -1, RuntimeContextType.LIST);
            indexRegs.add(bc.lastResultReg);
        }
        int indicesListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(indicesListReg);
        bc.emit(indexRegs.size());
        for (int indexReg : indexRegs) {
            bc.emitReg(indexReg);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.ARRAY_KV_SLICE_DELETE);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.emitReg(indicesListReg);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteArrow(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrowAccess) {
        if (arrowAccess.right instanceof HashLiteralNode) {
            compileDeleteChainValue(bc, arrowAccess.left, node.getIndex());
            int refReg = bc.lastResultReg;
            int hashReg = derefHash(bc, refReg, node.getIndex());
            int keyReg = compileHashKey(bc, arrowAccess.right);
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.HASH_DELETE);
            bc.emitReg(rd);
            bc.emitReg(hashReg);
            bc.emitReg(keyReg);
            bc.emit(bc.currentCallContext == RuntimeContextType.RUNTIME ? -1 : bc.currentCallContext);
            bc.lastResultReg = rd;
        } else if (arrowAccess.right instanceof ArrayLiteralNode indexNode) {
            bc.compileNode(arrowAccess.left, -1, RuntimeContextType.SCALAR);
            int refReg = bc.lastResultReg;
            int arrayReg = derefArray(bc, refReg, node.getIndex());
            if (indexNode.elements.isEmpty()) {
                bc.throwCompilerException("Array index required for delete");
                return;
            }
            // Compile index in SCALAR context
            bc.compileNode(indexNode.elements.get(0), -1, RuntimeContextType.SCALAR);
            int indexReg = bc.lastResultReg;
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.ARRAY_DELETE);
            bc.emitReg(rd);
            bc.emitReg(arrayReg);
            bc.emitReg(indexReg);
            bc.lastResultReg = rd;
        } else {
            visitDeleteGeneric(bc, arrowAccess);
        }
    }

    private static void compileDeleteChainValue(BytecodeCompiler bc, Node expression, int tokenIndex) {
        if (expression instanceof BinaryOperatorNode access
                && (access.operator.equals("->") || access.operator.equals("{"))
                && access.right instanceof HashLiteralNode) {
            int hashReg;
            if (access.operator.equals("{")
                    && !(access.left instanceof BinaryOperatorNode)) {
                hashReg = resolveHashFromBinaryOp(bc, access, tokenIndex);
            } else {
                compileDeleteChainValue(bc, access.left, tokenIndex);
                hashReg = derefHash(bc, bc.lastResultReg, tokenIndex);
            }
            int keyReg = compileHashKey(bc, access.right);
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.HASH_GET_FOR_DELETE);
            bc.emitReg(rd);
            bc.emitReg(hashReg);
            bc.emitReg(keyReg);
            bc.lastResultReg = rd;
            return;
        }
        bc.compileNode(expression, -1, RuntimeContextType.SCALAR);
    }

    private static void visitDeleteGeneric(BytecodeCompiler bc, Node arg) {
        arg.accept(bc);
        int argReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.DELETE);
        bc.emitReg(rd);
        bc.emitReg(argReg);
        bc.lastResultReg = rd;
    }

    private static int resolveHashSliceTarget(BytecodeCompiler bc, OperatorNode node, OperatorNode leftOp, String error) {
        if (leftOp.operand instanceof IdentifierNode id) {
            return loadHashVariable(bc, id.name);
        }
        if (leftOp.operand instanceof OperatorNode
                || leftOp.operand instanceof BlockNode
                || leftOp.operand instanceof BinaryOperatorNode) {
            bc.compileNode(leftOp.operand, -1, RuntimeContextType.SCALAR);
            return derefHash(bc, bc.lastResultReg, node.getIndex());
        }
        bc.throwCompilerException(error);
        return -1;
    }

    private static int resolveArraySliceTarget(BytecodeCompiler bc, OperatorNode node, OperatorNode leftOp, String error) {
        if (leftOp.operand instanceof IdentifierNode id) {
            return loadArrayVariable(bc, id.name);
        }
        if (leftOp.operand instanceof OperatorNode
                || leftOp.operand instanceof BlockNode
                || leftOp.operand instanceof BinaryOperatorNode) {
            bc.compileNode(leftOp.operand, -1, RuntimeContextType.SCALAR);
            return derefArray(bc, bc.lastResultReg, node.getIndex());
        }
        bc.throwCompilerException(error);
        return -1;
    }

    private static int loadHashVariable(BytecodeCompiler bc, String name) {
        String hashVarName = "%" + name;
        if (bc.hasVariable(hashVarName)) {
            return bc.getVariableRegister(hashVarName);
        }
        int hashReg = bc.allocateRegister();
        String globalHashName = NameNormalizer.normalizeVariableName(name, bc.getCurrentPackage());
        int nameIdx = bc.addToStringPool(globalHashName);
        bc.emit(Opcodes.LOAD_GLOBAL_HASH);
        bc.emitReg(hashReg);
        bc.emit(nameIdx);
        return hashReg;
    }

    private static int loadArrayVariable(BytecodeCompiler bc, String name) {
        String arrayVarName = "@" + name;
        if (bc.hasVariable(arrayVarName)) {
            return bc.getVariableRegister(arrayVarName);
        }
        int arrayReg = bc.allocateRegister();
        String globalArrayName = NameNormalizer.normalizeVariableName(name, bc.getCurrentPackage());
        int nameIdx = bc.addToStringPool(globalArrayName);
        bc.emit(Opcodes.LOAD_GLOBAL_ARRAY);
        bc.emitReg(arrayReg);
        bc.emit(nameIdx);
        return arrayReg;
    }

    private static int resolveHashFromBinaryOp(BytecodeCompiler bc, BinaryOperatorNode hashAccess, int tokenIndex) {
        if (hashAccess.left instanceof OperatorNode leftOp) {
            if (leftOp.operator.equals("$") && leftOp.operand instanceof IdentifierNode id) {
                String hashVarName = "%" + id.name;
                if (bc.hasVariable(hashVarName)) {
                    return bc.getVariableRegister(hashVarName);
                }
                int hashReg = bc.allocateRegister();
                String globalHashName = NameNormalizer.normalizeVariableName(id.name, bc.getCurrentPackage());
                int nameIdx = bc.addToStringPool(globalHashName);
                bc.emit(Opcodes.LOAD_GLOBAL_HASH);
                bc.emitReg(hashReg);
                bc.emit(nameIdx);
                return hashReg;
            } else {
                // Compile operand in SCALAR context to ensure we get a result register
                bc.compileNode(leftOp.operand, -1, RuntimeContextType.SCALAR);
                int scalarReg = bc.lastResultReg;
                return derefHash(bc, scalarReg, tokenIndex);
            }
        } else if (hashAccess.left instanceof BinaryOperatorNode) {
            // Compile in SCALAR context to ensure we get a result register
            bc.compileNode(hashAccess.left, -1, RuntimeContextType.SCALAR);
            int scalarReg = bc.lastResultReg;
            return derefHash(bc, scalarReg, tokenIndex);
        }
        bc.throwCompilerException("Hash access requires variable or expression on left side");
        return -1;
    }

    private static int derefHash(BytecodeCompiler bc, int scalarReg, int tokenIndex) {
        int hashReg = bc.allocateRegister();
        if (bc.isStrictRefsEnabled()) {
            bc.emitWithToken(Opcodes.DEREF_HASH, tokenIndex);
            bc.emitReg(hashReg);
            bc.emitReg(scalarReg);
        } else {
            int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
            bc.emitWithToken(Opcodes.DEREF_HASH_NONSTRICT, tokenIndex);
            bc.emitReg(hashReg);
            bc.emitReg(scalarReg);
            bc.emit(pkgIdx);
        }
        return hashReg;
    }

    private static int derefArray(BytecodeCompiler bc, int scalarReg, int tokenIndex) {
        int arrayReg = bc.allocateRegister();
        if (bc.isStrictRefsEnabled()) {
            bc.emitWithToken(Opcodes.DEREF_ARRAY, tokenIndex);
            bc.emitReg(arrayReg);
            bc.emitReg(scalarReg);
        } else {
            int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
            bc.emitWithToken(Opcodes.DEREF_ARRAY_NONSTRICT, tokenIndex);
            bc.emitReg(arrayReg);
            bc.emitReg(scalarReg);
            bc.emit(pkgIdx);
        }
        return arrayReg;
    }

    private static int compileHashKey(BytecodeCompiler bc, Node keySpec) {
        if (keySpec instanceof HashLiteralNode keyNode && !keyNode.elements.isEmpty()) {
            Node keyElement = keyNode.elements.get(0);
            if (keyElement instanceof IdentifierNode id) {
                int keyReg = bc.allocateRegister();
                int keyIdx = bc.addToStringPool(id.name);
                bc.emit(Opcodes.LOAD_STRING);
                bc.emitReg(keyReg);
                bc.emit(keyIdx);
                return keyReg;
            } else {
                // Compile in scalar context to ensure we get a RuntimeScalar
                bc.compileNode(keyElement, -1, RuntimeContextType.SCALAR);
                return bc.lastResultReg;
            }
        } else {
            // Compile in scalar context to ensure we get a RuntimeScalar
            bc.compileNode(keySpec, -1, RuntimeContextType.SCALAR);
            return bc.lastResultReg;
        }
    }

    static int compileArrayForExistsDelete(BytecodeCompiler bc, BinaryOperatorNode arrayAccess) {
        if (arrayAccess.left instanceof OperatorNode leftOp && leftOp.operator.equals("$")) {
            if (leftOp.operand instanceof IdentifierNode id) {
                String varName = id.name;
                String arrayVarName = "@" + varName;
                if (bc.hasVariable(arrayVarName)) {
                    return bc.getVariableRegister(arrayVarName);
                } else {
                    int arrayReg = bc.allocateRegister();
                    String globalArrayName = NameNormalizer.normalizeVariableName(varName, bc.getCurrentPackage());
                    int nameIdx = bc.addToStringPool(globalArrayName);
                    bc.emit(Opcodes.LOAD_GLOBAL_ARRAY);
                    bc.emitReg(arrayReg);
                    bc.emit(nameIdx);
                    return arrayReg;
                }
            } else {
                bc.compileNode(leftOp.operand, -1, RuntimeContextType.SCALAR);
                int scalarReg = bc.lastResultReg;
                return derefArray(bc, scalarReg, arrayAccess.getIndex());
            }
        }
        bc.throwCompilerException("Array exists/delete requires simple array variable");
        return -1;
    }

    static int compileArrayIndex(BytecodeCompiler bc, BinaryOperatorNode arrayAccess) {
        if (!(arrayAccess.right instanceof ArrayLiteralNode indexNode) || indexNode.elements.isEmpty()) {
            bc.throwCompilerException("Array exists/delete requires index");
            return -1;
        }
        // Compile in scalar context to ensure we get a RuntimeScalar
        bc.compileNode(indexNode.elements.get(0), -1, RuntimeContextType.SCALAR);
        return bc.lastResultReg;
    }

    /**
     * Handles `delete local` in the bytecode interpreter.
     * Mirrors visitDelete but uses HASH_DELETE_LOCAL / ARRAY_DELETE_LOCAL opcodes.
     */
    public static void visitDeleteLocal(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode list) || list.elements.isEmpty()) {
            bc.throwCompilerException("delete local requires an argument");
            return;
        }
        Node arg = list.elements.get(0);
        if (arg instanceof BinaryOperatorNode binOp) {
            switch (binOp.operator) {
                case "{" -> visitDeleteLocalHash(bc, node, binOp);
                case "[" -> visitDeleteLocalArray(bc, node, binOp);
                case "->" -> visitDeleteLocalArrow(bc, node, binOp);
                default -> bc.throwCompilerException("delete local requires hash or array element");
            }
        } else {
            bc.throwCompilerException("delete local requires hash or array element");
        }
    }

    private static void visitDeleteLocalHash(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode hashAccess) {
        if (hashAccess.left instanceof OperatorNode leftOp && leftOp.operator.equals("@")) {
            visitDeleteLocalHashSlice(bc, node, hashAccess, leftOp);
            return;
        }
        int hashReg = resolveHashFromBinaryOp(bc, hashAccess, node.getIndex());
        int keyReg = compileHashKey(bc, hashAccess.right);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.HASH_DELETE_LOCAL);
        bc.emitReg(rd);
        bc.emitReg(hashReg);
        bc.emitReg(keyReg);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteLocalHashSlice(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode hashAccess, OperatorNode leftOp) {
        int hashReg = resolveHashSliceTarget(bc, node, leftOp, "Hash slice delete local requires identifier or reference");
        if (hashReg < 0) return;
        if (!(hashAccess.right instanceof HashLiteralNode keysNode)) {
            bc.throwCompilerException("Hash slice delete local requires HashLiteralNode");
            return;
        }
        List<Integer> keyRegs = new ArrayList<>();
        for (Node keyElement : keysNode.elements) {
            if (keyElement instanceof IdentifierNode keyId) {
                int keyReg = bc.allocateRegister();
                int keyIdx = bc.addToStringPool(keyId.name);
                bc.emit(Opcodes.LOAD_STRING);
                bc.emitReg(keyReg);
                bc.emit(keyIdx);
                keyRegs.add(keyReg);
            } else {
                bc.compileNode(keyElement, -1, RuntimeContextType.LIST);
                keyRegs.add(bc.lastResultReg);
            }
        }
        int keysListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(keysListReg);
        bc.emit(keyRegs.size());
        for (int keyReg : keyRegs) {
            bc.emitReg(keyReg);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.HASH_SLICE_DELETE_LOCAL);
        bc.emitReg(rd);
        bc.emitReg(hashReg);
        bc.emitReg(keysListReg);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteLocalArray(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrayAccess) {
        if (arrayAccess.left instanceof OperatorNode leftOp && leftOp.operator.equals("@")) {
            visitDeleteLocalArraySlice(bc, node, arrayAccess, leftOp);
            return;
        }
        int arrayReg = compileArrayForExistsDelete(bc, arrayAccess);
        int indexReg = compileArrayIndex(bc, arrayAccess);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.ARRAY_DELETE_LOCAL);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.emitReg(indexReg);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteLocalArraySlice(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrayAccess, OperatorNode leftOp) {
        int arrayReg = resolveArraySliceTarget(bc, node, leftOp, "Array slice delete local requires identifier or reference");
        if (arrayReg < 0) return;
        if (!(arrayAccess.right instanceof ArrayLiteralNode indicesNode)) {
            bc.throwCompilerException("Array slice delete local requires ArrayLiteralNode");
            return;
        }
        List<Integer> indexRegs = new ArrayList<>();
        for (Node indexElement : indicesNode.elements) {
            bc.compileNode(indexElement, -1, RuntimeContextType.LIST);
            indexRegs.add(bc.lastResultReg);
        }
        int indicesListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(indicesListReg);
        bc.emit(indexRegs.size());
        for (int indexReg : indexRegs) {
            bc.emitReg(indexReg);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.ARRAY_SLICE_DELETE_LOCAL);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.emitReg(indicesListReg);
        bc.lastResultReg = rd;
    }

    private static void visitDeleteLocalArrow(BytecodeCompiler bc, OperatorNode node, BinaryOperatorNode arrowAccess) {
        if (arrowAccess.right instanceof HashLiteralNode) {
            bc.compileNode(arrowAccess.left, -1, RuntimeContextType.SCALAR);
            int refReg = bc.lastResultReg;
            int hashReg = derefHash(bc, refReg, node.getIndex());
            int keyReg = compileHashKey(bc, arrowAccess.right);
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.HASH_DELETE_LOCAL);
            bc.emitReg(rd);
            bc.emitReg(hashReg);
            bc.emitReg(keyReg);
            bc.lastResultReg = rd;
        } else if (arrowAccess.right instanceof ArrayLiteralNode indexNode) {
            bc.compileNode(arrowAccess.left, -1, RuntimeContextType.SCALAR);
            int refReg = bc.lastResultReg;
            int arrayReg = derefArray(bc, refReg, node.getIndex());
            if (indexNode.elements.isEmpty()) {
                bc.throwCompilerException("Array index required for delete local");
                return;
            }
            bc.compileNode(indexNode.elements.get(0), -1, RuntimeContextType.SCALAR);
            int indexReg = bc.lastResultReg;
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.ARRAY_DELETE_LOCAL);
            bc.emitReg(rd);
            bc.emitReg(arrayReg);
            bc.emitReg(indexReg);
            bc.lastResultReg = rd;
        } else {
            bc.throwCompilerException("delete local requires hash or array element");
        }
    }
}
