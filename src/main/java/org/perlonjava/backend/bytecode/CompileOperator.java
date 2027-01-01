package org.perlonjava.backend.bytecode;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.analysis.BooleanCallContext;
import org.perlonjava.frontend.analysis.RegexLiteralAnalyzer;
import org.perlonjava.frontend.parser.StringParser;
import org.perlonjava.runtime.NamedCharacterExpansionMap;
import org.perlonjava.runtime.operators.ScalarGlobOperator;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.perlmodule.Version;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class CompileOperator {
    private static String posAggregateOperand(Node operand) {
        if (operand instanceof ListNode list && list.elements.size() == 1) {
            operand = list.elements.getFirst();
        }
        if (operand instanceof OperatorNode operator
                && (operator.operator.equals("@") || operator.operator.equals("%"))) {
            return operator.operator.equals("@") ? "array" : "hash";
        }
        return null;
    }

    private static void emitSubroutineExitCleanup(BytecodeCompiler bc, int returnReg) {
        java.util.List<Integer> scalarIdxs = bc.myScalarCleanupIndicesInScope(0);
        for (int idx : scalarIdxs) {
            if (idx == returnReg) continue;
            bc.emit(Opcodes.SCOPE_EXIT_CLEANUP);
            bc.emitReg(idx);
        }
        java.util.List<Integer> hashIdxs = bc.myHashCleanupIndicesInScope(0);
        for (int idx : hashIdxs) {
            bc.emit(Opcodes.SCOPE_EXIT_CLEANUP_HASH);
            bc.emitReg(idx);
        }
        java.util.List<Integer> arrayIdxs = bc.myArrayCleanupIndicesInScope(0);
        for (int idx : arrayIdxs) {
            bc.emit(Opcodes.SCOPE_EXIT_CLEANUP_ARRAY);
            bc.emitReg(idx);
        }
    }

    /** True when a parsed call argument is the current frame's literal {@code @_}. */
    private static boolean isAtUnderscore(Node node) {
        if (node instanceof ListNode list && list.elements.size() == 1) {
            return isAtUnderscore(list.elements.getFirst());
        }
        return node instanceof OperatorNode op
                && op.operator.equals("@")
                && op.operand instanceof IdentifierNode id
                && id.name.equals("_");
    }

    private static void compileScalarOperand(BytecodeCompiler bc, OperatorNode node, String opName) {
        if (node.operand instanceof ListNode list) {
            if (!list.elements.isEmpty()) {
                bc.compileNode(list.elements.get(0), -1, RuntimeContextType.SCALAR);
            } else {
                bc.throwCompilerException(opName + " requires an argument");
            }
        } else {
            bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
        }
    }

    private static Node singleUndefOperand(Node operand) {
        if (operand instanceof ListNode list && list.elements.size() == 1) {
            return list.elements.get(0);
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

    private static void compileScalarUndefTarget(BytecodeCompiler bc, Node operand) {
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
        bc.compileNode(operand, -1, context);
    }

    private static short selectCaseOpcode(BytecodeCompiler bc, short normalOpcode, short bytesOpcode, short unicodeOpcode) {
        if (bc.isBytesEnabled()) {
            return bytesOpcode;
        }
        if (bc.symbolTable != null && bc.symbolTable.isFeatureCategoryEnabled("unicode_strings")) {
            return unicodeOpcode;
        }
        return normalOpcode;
    }

    private static int compileArrayForExistsDelete(BytecodeCompiler bc, BinaryOperatorNode arrayAccess, int tokenIndex) {
        if (!(arrayAccess.left instanceof OperatorNode leftOp) || !leftOp.operator.equals("$")
                || !(leftOp.operand instanceof IdentifierNode)) {
            bc.throwCompilerException("Array exists/delete requires simple array variable");
            return -1;
        }
        String varName = ((IdentifierNode) leftOp.operand).name;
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
    }

    private static int compileArrayIndex(BytecodeCompiler bc, BinaryOperatorNode arrayAccess) {
        if (!(arrayAccess.right instanceof ArrayLiteralNode indexNode) || indexNode.elements.isEmpty()) {
            bc.throwCompilerException("Array exists/delete requires index");
            return -1;
        }
        // Compile index in SCALAR context
        bc.compileNode(indexNode.elements.get(0), -1, RuntimeContextType.SCALAR);
        return bc.lastResultReg;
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
                leftOp.operand.accept(bc);
                int scalarReg = bc.lastResultReg;
                return derefHash(bc, scalarReg, tokenIndex);
            }
        } else if (hashAccess.left instanceof BinaryOperatorNode) {
            hashAccess.left.accept(bc);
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
                keyElement.accept(bc);
                return bc.lastResultReg;
            }
        } else {
            keySpec.accept(bc);
            return bc.lastResultReg;
        }
    }

    private static int resolveArrayOperand(BytecodeCompiler bc, OperatorNode node, String opName) {
        if (node.operand == null) {
            bc.throwCompilerException(opName + " requires array argument");
            return -1;
        }
        Node operand = node.operand;
        if (operand instanceof ListNode list && !list.elements.isEmpty()) {
            operand = list.elements.get(0);
        }
        operand = unwrapArrayDeclaration(operand);
        if (!(operand instanceof OperatorNode arrayOp) || !arrayOp.operator.equals("@")) {
            bc.throwCompilerException(opName + " requires array variable: " + opName + " @array");
            return -1;
        }
        if (arrayOp.operand instanceof IdentifierNode id) {
            String varName = "@" + id.name;
            if (bc.hasVariable(varName)) {
                return bc.getVariableRegister(varName);
            } else {
                int arrayReg = bc.allocateRegister();
                String globalArrayName = NameNormalizer.normalizeVariableName(id.name, bc.getCurrentPackage());
                int nameIdx = bc.addToStringPool(globalArrayName);
                bc.emit(Opcodes.LOAD_GLOBAL_ARRAY);
                bc.emitReg(arrayReg);
                bc.emit(nameIdx);
                return arrayReg;
            }
        } else if (arrayOp.operand != null) {
            // Postfix dereferences can wrap any scalar reference expression.
            bc.compileNode(arrayOp.operand, -1, RuntimeContextType.SCALAR);
            int refReg = bc.lastResultReg;
            int arrayReg = bc.allocateRegister();
            if (bc.isStrictRefsEnabled()) {
                bc.emitWithToken(Opcodes.DEREF_ARRAY, node.getIndex());
                bc.emitReg(arrayReg);
                bc.emitReg(refReg);
            } else {
                int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
                bc.emitWithToken(Opcodes.DEREF_ARRAY_NONSTRICT, node.getIndex());
                bc.emitReg(arrayReg);
                bc.emitReg(refReg);
                bc.emit(pkgIdx);
            }
            return arrayReg;
        } else {
            bc.throwCompilerException(opName + " requires array variable or dereferenced array");
            return -1;
        }
    }

    private static Node unwrapArrayDeclaration(Node operand) {
        if (operand instanceof OperatorNode declaration
                && (declaration.operator.equals("my")
                || declaration.operator.equals("our")
                || declaration.operator.equals("local"))) {
            operand = declaration.operand;
            if (operand instanceof ListNode list && list.elements.size() == 1) {
                operand = list.elements.get(0);
            }
        }
        return operand;
    }

    private static int emitLocationString(BytecodeCompiler bc, OperatorNode node) {
        String locationMsg;
        if (bc.errorUtil != null) {
            // Use getSourceLocationAccurate to honor #line directives.
            // warn/die report the enclosing statement's COP line, exactly like
            // caller, so "$ok\n  or warn ..." blames the statement's own line.
            int tokenIndex = bc.statementTokenIndex > 0 ? bc.statementTokenIndex : node.getIndex();
            var loc = bc.errorUtil.getSourceLocationAccurate(tokenIndex);
            locationMsg = " at " + loc.fileName() + " line " + loc.lineNumber();
        } else {
            Object lineObj = node.getAnnotation("line");
            Object fileObj = node.getAnnotation("file");
            if (lineObj != null && fileObj != null) {
                locationMsg = " at " + fileObj + " line " + lineObj;
            } else {
                locationMsg = " at " + bc.sourceName + " line " + bc.sourceLine;
            }
        }
        int locationReg = bc.allocateRegister();
        bc.emit(Opcodes.LOAD_STRING);
        bc.emitReg(locationReg);
        bc.emit(bc.addToStringPool(locationMsg));
        return locationReg;
    }

    /** 1 when {@code use feature 'unicode_strings'} adds implicit {@code /u} to regex literals. */
    private static int unicodeStringsImplicitUFlag(BytecodeCompiler bc) {
        return (bc.symbolTable != null && bc.symbolTable.isFeatureCategoryEnabled("unicode_strings")) ? 1 : 0;
    }

    private static int loadDefaultUnderscore(BytecodeCompiler bc) {
        if (bc.hasVariable("$_")) {
            return bc.getVariableRegister("$_");
        }
        int reg = bc.allocateRegister();
        int nameIdx = bc.addToStringPool("main::_");
        bc.emit(Opcodes.LOAD_GLOBAL_SCALAR);
        bc.emitReg(reg);
        bc.emit(nameIdx);
        return reg;
    }

    private static int regexWarningState(OperatorNode node) {
        if (Boolean.TRUE.equals(node.getAnnotation("regexWarningsSuppressed"))) return -1;
        if (Boolean.TRUE.equals(node.getAnnotation("regexWarningsFatal"))) return 2;
        return Boolean.TRUE.equals(node.getAnnotation("regexWarningsEnabled")) ? 1 : 0;
    }

    private static int regexWarningBitsIndex(BytecodeCompiler bc, OperatorNode node) {
        Object bits = node.getAnnotation("regexWarningBits");
        return bits instanceof String string ? bc.addToStringPool(string) : -1;
    }

    private static int namedCharacterExpansionIndex(
            BytecodeCompiler bc, OperatorNode node, ListNode operand) {
        Object expansions = node.getAnnotation(
                StringParser.LEXICAL_NAMED_CHARACTER_EXPANSIONS);
        if (expansions == null) {
            expansions = operand.getAnnotation(
                    StringParser.LEXICAL_NAMED_CHARACTER_EXPANSIONS);
        }
        return expansions instanceof NamedCharacterExpansionMap map
                ? bc.addToConstantPool(map) : -1;
    }

    private static int regexTargetNameIndex(BytecodeCompiler bc, Node node) {
        if (node instanceof OperatorNode operator
                && operator.operator.equals("$")
                && operator.operand instanceof IdentifierNode identifier) {
            return bc.addToStringPool("$" + identifier.name);
        }
        return -1;
    }

    private static void visitMatchRegex(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode args) || args.elements.size() < 2) {
            bc.throwCompilerException("matchRegex requires pattern and flags");
            return;
        }
        int stringReg = -1;
        if (args.elements.size() > 2) {
            Node target = args.elements.get(2);
            if (target instanceof StringNode literal) {
                stringReg = bc.compileStableRegexLiteral(literal);
            } else {
                // Perl evaluates a bound match's left operand before the
                // interpolated pattern. The target may mutate variables used
                // by the pattern, so preserve that order in the emitted code.
                bc.compileNode(target, -1, RuntimeContextType.SCALAR);
                stringReg = bc.lastResultReg;
            }
        }
        // A static match literal has no Perl-visible qr// value: it is consumed
        // immediately by MATCH_REGEX.  Keep one wrapper per call site so the
        // interpreter does not clone the cached native program on every trip
        // through a loop.  qr// construction deliberately does not use this
        // path, because each evaluation produces a distinct Perl value.
        boolean literalMatch = RegexLiteralAnalyzer.constantString(args.elements.get(0)) != null;
        boolean needsCallsiteCache = literalMatch;
        Node flagsNode = args.elements.get(1);
        if (flagsNode instanceof StringNode) {
            String flags = ((StringNode) flagsNode).value;
            needsCallsiteCache |= flags.contains("o") || flags.contains("?");
        }
        args.elements.get(0).accept(bc);
        int patternReg = bc.lastResultReg;
        flagsNode.accept(bc);
        int flagsReg = bc.lastResultReg;
        int regexReg = bc.allocateRegister();
        int callsiteId = bc.allocateCallsiteId();
        bc.emit(Opcodes.QUOTE_REGEX_O);
        bc.emitReg(regexReg);
        bc.emitReg(patternReg);
        bc.emitReg(flagsReg);
        bc.emitReg(needsCallsiteCache ? callsiteId : -callsiteId);
        bc.emit(unicodeStringsImplicitUFlag(bc));
        bc.emit(regexWarningState(node));
        bc.emit(regexWarningBitsIndex(bc, node));
        bc.emit(0);
        bc.emit(namedCharacterExpansionIndex(bc, node, args));
        if (args.elements.size() <= 2) {
            stringReg = loadDefaultUnderscore(bc);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.MATCH_REGEX);
        bc.emitReg(rd);
        bc.emitReg(stringReg);
        bc.emitReg(regexReg);
        bc.emit(bc.currentCallContext);
        bc.emit(bc.isBytesEnabled() ? 1 : 0);
        bc.emit(regexTargetNameIndex(bc,
                args.elements.size() > 2 ? args.elements.get(2) : null));
        bc.lastResultReg = rd;
    }

    /** Compile a bare regex endpoint in a scalar flip-flop as a match on {@code $_}. */
    static int compileImplicitRegexMatch(BytecodeCompiler bc, OperatorNode quoteRegex) {
        OperatorNode match = new OperatorNode("matchRegex", quoteRegex.operand, quoteRegex.getIndex());
        match.annotations = quoteRegex.annotations;
        int previousContext = bc.currentCallContext;
        bc.currentCallContext = RuntimeContextType.SCALAR;
        try {
            visitMatchRegex(bc, match);
            return bc.lastResultReg;
        } finally {
            bc.currentCallContext = previousContext;
        }
    }

    private static void visitReplaceRegex(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode args) || args.elements.size() < 3) {
            bc.throwCompilerException("replaceRegex requires pattern, replacement, and flags");
            return;
        }
        args.elements.get(0).accept(bc);
        int patternReg = bc.lastResultReg;
        args.elements.get(1).accept(bc);
        int replacementReg = bc.lastResultReg;
        args.elements.get(2).accept(bc);
        int flagsReg = bc.lastResultReg;
        int regexReg = bc.allocateRegister();
        bc.emit(Opcodes.GET_REPLACEMENT_REGEX);
        bc.emitReg(regexReg);
        bc.emitReg(patternReg);
        bc.emitReg(replacementReg);
        bc.emitReg(flagsReg);
        bc.emitReg(1);  // @_ register - pass caller's args for replacement code
        bc.emit(unicodeStringsImplicitUFlag(bc));
        bc.emit(regexWarningState(node));
        bc.emit(bc.isBytesEnabled() ? 1 : 0);
        int stringReg;
        if (args.elements.size() > 3) {
            boolean nonDestructive = args.elements.get(2) instanceof StringNode flags
                    && flags.value.contains("r");
            bc.compileNode(args.elements.get(3), -1,
                    nonDestructive ? RuntimeContextType.SCALAR : RuntimeContextType.LVALUE);
            stringReg = bc.lastResultReg;
        } else {
            stringReg = loadDefaultUnderscore(bc);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.MATCH_REGEX);
        bc.emitReg(rd);
        bc.emitReg(stringReg);
        bc.emitReg(regexReg);
        bc.emit(bc.currentCallContext);
        bc.emit(bc.isBytesEnabled() ? 1 : 0);
        bc.emit(regexTargetNameIndex(bc,
                args.elements.size() > 3 ? args.elements.get(3) : null));
        bc.lastResultReg = rd;
    }

    private static void visitOpen(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode argsList) || argsList.elements.isEmpty()) {
            bc.throwCompilerException("open requires arguments");
            return;
        }
        String fileHandleName = openTargetName(argsList.elements.getFirst());
        if (fileHandleName != null) {
            bc.emit(Opcodes.SET_LAST_READLINE_HANDLE_NAME);
            bc.emit(bc.addToStringPool(fileHandleName));
        }
        int argsReg = bc.allocateRegister();
        bc.emit(Opcodes.NEW_ARRAY);
        bc.emitReg(argsReg);
        int fhReg = -1;
        boolean first = true;
        for (int i = 0; i < argsList.elements.size(); i++) {
            Node arg = argsList.elements.get(i);
            String argumentContext = (String) arg.getAnnotation("context");
            if (i > 0 && !"SCALAR".equals(argumentContext)) {
                // open's prototype is *;$@: the handle and optional mode are
                // scalar, while command arguments after them are a slurpy
                // list. Preserve list context so map/grep and array operands
                // expand into separate command arguments, even when open's
                // return value is itself used in scalar context.
                bc.compileNode(arg, -1, RuntimeContextType.LIST);
            } else {
                arg.accept(bc);
            }
            int elemReg = bc.lastResultReg;
            if (first) { fhReg = elemReg; first = false; }
            bc.emit(Opcodes.ARRAY_PUSH);
            bc.emitReg(argsReg);
            bc.emitReg(elemReg);
        }
        // OPEN returns a Boolean status, separate from the lexical filehandle
        // passed in argsReg. Do not reuse a caller's output register here: it
        // can be that filehandle's lexical cell, and ALIAS would move its
        // cleanup-stack registration onto the Boolean result.
        int rd = bc.allocateRegister();
        bc.emit(Opcodes.OPEN);
        bc.emitReg(rd);
        bc.emit(bc.currentCallContext);
        bc.emitReg(argsReg);
        if (fhReg >= 0) {
            int idx0Reg = bc.allocateRegister();
            bc.emit(Opcodes.LOAD_INT);
            bc.emitReg(idx0Reg);
            bc.emit(0);
            int gotReg = bc.allocateRegister();
            bc.emit(Opcodes.ARRAY_GET);
            bc.emitReg(gotReg);
            bc.emitReg(argsReg);
            bc.emitReg(idx0Reg);
            bc.emit(Opcodes.SET_SCALAR);
            bc.emitReg(fhReg);
            bc.emitReg(gotReg);
        }
        // The interpreter materializes open's arguments in a temporary
        // RuntimeArray. RuntimeArray.push() gives that array ownership of
        // tracked references, so release those copies once open has consumed
        // them. The JVM backend uses a non-owning argument list and does not
        // need this balancing cleanup.
        bc.emit(Opcodes.SCOPE_EXIT_CLEANUP_ARRAY);
        bc.emitReg(argsReg);
        bc.lastResultReg = rd;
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

    private static void visitSubstr(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode args) || args.elements.size() < 2) {
            bc.throwCompilerException("substr requires at least 2 arguments");
            return;
        }
        java.util.List<Integer> argRegs = new java.util.ArrayList<>();
        for (int i = 0; i < args.elements.size(); i++) {
            Node arg = args.elements.get(i);
            int argContext = i == 0
                    && (args.elements.size() > 3
                    || bc.currentCallContext == RuntimeContextType.LVALUE)
                    ? RuntimeContextType.LVALUE : RuntimeContextType.SCALAR;
            bc.compileNode(arg, -1, argContext);
            argRegs.add(bc.lastResultReg);
        }
        int argsListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(argsListReg);
        bc.emit(argRegs.size());
        for (int argReg : argRegs) bc.emitReg(argReg);
        int rd = bc.allocateOutputRegister();
        
        // Check if substr warnings are enabled at compile time
        boolean warnSubstr = bc.symbolTable != null && bc.symbolTable.isWarningCategoryEnabled("substr");
        bc.emit(warnSubstr ? Opcodes.SUBSTR_VAR : Opcodes.SUBSTR_VAR_NO_WARN);
        
        bc.emitReg(rd);
        bc.emitReg(argsListReg);
        bc.emit(bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitChomp(BytecodeCompiler bc, OperatorNode node) {
        boolean noArgs = node.operand == null ||
                (node.operand instanceof ListNode l && l.elements.isEmpty());
        int targetReg;
        if (noArgs) {
            targetReg = loadDefaultUnderscore(bc);
        } else {
            // Compile operand in LIST context so RuntimeList.chomp() handles all elements
            bc.compileNode(node.operand, -1, RuntimeContextType.LIST);
            targetReg = bc.lastResultReg;
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.CHOMP);
        bc.emitReg(rd);
        bc.emitReg(targetReg);
        bc.lastResultReg = rd;
    }

    private static void visitSprintf(BytecodeCompiler bc, OperatorNode node) {
        if (!(node.operand instanceof ListNode list) || list.elements.isEmpty()) {
            bc.throwCompilerException("sprintf requires a format argument");
            return;
        }
        bc.compileNode(list.elements.get(0), -1, RuntimeContextType.SCALAR);
        int formatReg = bc.lastResultReg;
        java.util.List<Integer> argRegs = new java.util.ArrayList<>();
        for (int i = 1; i < list.elements.size(); i++) {
            bc.compileNode(list.elements.get(i), -1, RuntimeContextType.LIST);
            argRegs.add(bc.lastResultReg);
        }
        int listReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST);
        bc.emitReg(listReg);
        bc.emit(argRegs.size());
        for (int argReg : argRegs) bc.emitReg(argReg);
        int rd = bc.allocateOutputRegister();
        bc.emit(bc.isBytesEnabled() ? Opcodes.SPRINTF_BYTES : Opcodes.SPRINTF);
        bc.emitReg(rd);
        bc.emitReg(formatReg);
        bc.emitReg(listReg);
        bc.lastResultReg = rd;
    }

    private static void emitSimpleUnary(BytecodeCompiler bc, OperatorNode node, short opcode) {
        node.operand.accept(bc);
        int rs = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(opcode);
        bc.emitReg(rd);
        bc.emitReg(rs);
        bc.lastResultReg = rd;
    }

    private static void emitSimpleUnaryScalar(BytecodeCompiler bc, OperatorNode node, short opcode) {
        bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
        int rs = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(opcode);
        bc.emitReg(rd);
        bc.emitReg(rs);
        bc.lastResultReg = rd;
    }

    /**
     * `keys %tied` in boolean context uses the hash scalar operation, which
     * dispatches SCALAR when supplied. It is not the ordinary scalar-count
     * form of keys, which iterates FIRSTKEY/NEXTKEY.
     */
    private static void emitLogicalNot(BytecodeCompiler bc, OperatorNode node, short opcode) {
        Node logicalOperand = node.operand;
        if (logicalOperand instanceof ListNode list && list.elements.size() == 1) {
            logicalOperand = list.elements.getFirst();
        }
        if (logicalOperand instanceof OperatorNode operand && "keys".equals(operand.operator)) {
            if (operand.operand == null) {
                bc.throwCompilerException("keys requires a hash argument");
                return;
            }
            if (operand.operand instanceof OperatorNode dereference && "%".equals(dereference.operator)) {
                dereference.setAnnotation("keysBooleanHashDereference", true);
            }
            bc.compileNode(operand.operand, -1, RuntimeContextType.LIST);
            int hashReg = bc.lastResultReg;
            int scalarReg = bc.allocateOutputRegister();
            bc.emit(Opcodes.HASH_KEYS_SCALAR);
            bc.emitReg(scalarReg);
            bc.emitReg(hashReg);
            bc.emit(1);
            int rd = bc.allocateOutputRegister();
            bc.emit(opcode);
            bc.emitReg(rd);
            bc.emitReg(scalarReg);
            bc.lastResultReg = rd;
            return;
        }
        BooleanCallContext.markDirectCall(logicalOperand);
        bc.compileNode(logicalOperand, -1, RuntimeContextType.SCALAR);
        int scalarReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(opcode);
        bc.emitReg(rd);
        bc.emitReg(scalarReg);
        bc.lastResultReg = rd;
    }

    private static void visitDieWarn(BytecodeCompiler bc, OperatorNode node, String op) {
        short opcode = op.equals("die") ? Opcodes.DIE : Opcodes.WARN;
        int msgReg;
        if (node.operand != null) {
            // die/warn consume their operand as an argument list even when the
            // enclosing expression is scalar.  Compiling `die @_` in scalar
            // context turns the message into @_\'s count (for example "1")
            // instead of rethrowing the warning text.
            bc.compileNode(node.operand, -1, RuntimeContextType.LIST);
            msgReg = bc.lastResultReg;
        } else {
            msgReg = bc.allocateRegister();
            bc.emit(Opcodes.LOAD_UNDEF);
            bc.emitReg(msgReg);
        }
        int locationReg = emitLocationString(bc, node);
        bc.emitWithToken(opcode, node.getIndex());
        bc.emitReg(msgReg);
        bc.emitReg(locationReg);
        if (op.equals("die")) {
            bc.lastResultReg = -1;
        } else {
            int resultReg = bc.allocateRegister();
            bc.emit(Opcodes.LOAD_INT);
            bc.emitReg(resultReg);
            bc.emitInt(1);
            bc.lastResultReg = resultReg;
        }
    }

    /**
     * Handles `defined` operator with special case for `defined *$var`.
     * Perl allows `defined *$var` even under strict refs without auto-vivifying.
     */
    private static void visitDefined(BytecodeCompiler bc, OperatorNode node) {
        markDefinedArrayProbeInputs(node.operand, true);
        // Check for special cases
        if (node.operand instanceof ListNode listNode && listNode.elements.size() == 1) {
            Node operand = listNode.elements.getFirst();
            // Handle defined(+expr) by unwrapping the +
            if (operand instanceof OperatorNode opNode && opNode.operator.equals("+")) {
                operand = opNode.operand;
            }
            if (operand instanceof OperatorNode opNode && opNode.operator.equals("*")) {
                // defined *$var - use special handling that doesn't throw strict refs
                opNode.operand.accept(bc);
                int scalarReg = bc.lastResultReg;
                int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
                int rd = bc.allocateOutputRegister();
                bc.emit(Opcodes.DEFINED_GLOB);
                bc.emitReg(rd);
                bc.emitReg(scalarReg);
                bc.emit(pkgIdx);
                bc.lastResultReg = rd;
                return;
            }
            if (operand instanceof OperatorNode opNode && opNode.operator.equals("$")
                    && opNode.operand instanceof BlockNode) {
                bc.compileNode(opNode.operand, -1, RuntimeContextType.SCALAR);
                int scalarReg = bc.lastResultReg;
                int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
                int rd = bc.allocateOutputRegister();
                bc.emit(Opcodes.DEFINED_SCALAR_DEREF);
                bc.emitReg(rd);
                bc.emitReg(scalarReg);
                bc.emit(pkgIdx);
                bc.lastResultReg = rd;
                return;
            }
            // defined(&name) - use stash lookup to match JVM backend/Perl 5 behavior
            if (operand instanceof OperatorNode opNode && opNode.operator.equals("&")
                    && opNode.operand instanceof IdentifierNode idNode) {
                if (opNode.getAnnotation("parseTimeCodeRef") instanceof RuntimeScalar codeRef) {
                    // Keep the mutable named CODE slot here, not the detached CV
                    // snapshot used by an ordinary \&name expression.  Runtime
                    // undef must make defined(&name) false, while a BEGIN-time
                    // stash deletion after parsing must not retarget this
                    // already-compiled probe.
                    int codeRefReg = bc.allocateRegister();
                    int codeRefIdx = bc.addToConstantPool(codeRef);
                    bc.emit(Opcodes.LOAD_CONST);
                    bc.emitReg(codeRefReg);
                    bc.emit(codeRefIdx);
                    int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
                    int rd = bc.allocateOutputRegister();
                    bc.emit(Opcodes.DEFINED_CODE_DYNAMIC);
                    bc.emitReg(rd);
                    bc.emitReg(codeRefReg);
                    bc.emit(pkgIdx);
                    bc.lastResultReg = rd;
                    return;
                }

                String subName = NameNormalizer.normalizeVariableName(
                        idNode.name, bc.getCurrentPackage());
                int nameIdx = bc.addToStringPool(subName);
                int rd = bc.allocateOutputRegister();
                bc.emit(Opcodes.DEFINED_CODE);
                bc.emitReg(rd);
                bc.emit(nameIdx);
                bc.lastResultReg = rd;
                return;
            }
            // defined(&{expr}) - evaluate the symbolic name and do a fresh
            // CODE-slot lookup. Generic defined() on the returned CODE scalar
            // would incorrectly treat declared-but-undefined subs as defined.
            if (operand instanceof OperatorNode opNode && opNode.operator.equals("&")) {
                bc.compileNode(opNode.operand, -1, RuntimeContextType.SCALAR);
                int nameReg = bc.lastResultReg;
                int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
                int rd = bc.allocateOutputRegister();
                bc.emit(Opcodes.DEFINED_CODE_DYNAMIC);
                bc.emitReg(rd);
                bc.emitReg(nameReg);
                bc.emit(pkgIdx);
                bc.lastResultReg = rd;
                return;
            }
        }
        // Default case: regular defined
        emitSimpleUnaryScalar(bc, node, Opcodes.DEFINED);
    }

    /** Mark only intermediate array accesses: the final defined target remains a normal fetch. */
    private static void markDefinedArrayProbeInputs(Node node, boolean root) {
        if (node instanceof ListNode list) {
            for (Node element : list.elements) markDefinedArrayProbeInputs(element, true);
        } else if (node instanceof BinaryOperatorNode binary && binary.operator.equals("[")) {
            if (!root) binary.setAnnotation("definedProbeArrayAccess", true);
            markDefinedArrayProbeInputs(binary.left, false);
        } else if (node instanceof OperatorNode operator && operator.operator.equals("$")) {
            markDefinedArrayProbeInputs(operator.operand, root);
        }
    }

    private static void visitPopShiftOp(BytecodeCompiler bc, OperatorNode node, short opcode) {
        int arrayReg = resolveArrayOperand(bc, node, node.operator);
        int rd = bc.allocateOutputRegister();
        bc.emit(opcode);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.lastResultReg = rd;
    }

    private static void visitSimpleUnaryWithDefault(BytecodeCompiler bc, OperatorNode node, short opcode) {
        compileScalarOperand(bc, node, node.operator);
        int argReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(opcode);
        bc.emitReg(rd);
        bc.emitReg(argReg);
        bc.lastResultReg = rd;
    }

    private static void visitGenericListOpCase(BytecodeCompiler bc, OperatorNode node, short opcode) {
        int argsReg;
        boolean commandWithHandle = false;
        if (node.operand != null) {
            // qx// and readpipe have a scalar command argument even when the
            // result is consumed in list context.  Compiling their ListNode
            // operand in LIST context changes wantarray() in a command-building
            // subroutine (op/exec.t 25-26).
            if (opcode == Opcodes.QX && node.operand instanceof ListNode list && !list.elements.isEmpty()) {
                bc.compileNode(list.elements.getFirst(), -1, RuntimeContextType.SCALAR);
                int operandReg = bc.lastResultReg;
                argsReg = bc.allocateRegister();
                bc.emit(Opcodes.SCALAR_TO_LIST);
                bc.emitReg(argsReg);
                bc.emitReg(operandReg);
            } else {
            commandWithHandle = (opcode == Opcodes.SYSTEM || opcode == Opcodes.EXEC)
                    && node.operand instanceof ListNode list && list.handle != null;
            ListNode commandArgs = commandWithHandle ? (ListNode) node.operand : null;
            if (commandWithHandle) {
                commandArgs.elements.addFirst(commandArgs.handle);
            }
            try {
                bc.compileNode(node.operand, -1, RuntimeContextType.LIST);
            } finally {
                if (commandWithHandle) {
                    commandArgs.elements.removeFirst();
                }
            }
            int operandReg = bc.lastResultReg;
            argsReg = bc.allocateRegister();
            bc.emit(Opcodes.SCALAR_TO_LIST);
            bc.emitReg(argsReg);
            bc.emitReg(operandReg);
            }
        } else {
            argsReg = bc.allocateRegister();
            bc.emit(Opcodes.CREATE_LIST);
            bc.emitReg(argsReg);
            bc.emit(0);
        }
        int rd = bc.allocateOutputRegister();
        bc.emitWithToken(opcode, node.getIndex());
        bc.emitReg(rd);
        bc.emitReg(argsReg);
        int encodedContext = bc.currentCallContext;
        if (commandWithHandle) {
            encodedContext |= Opcodes.COMMAND_WITH_HANDLE_FLAG;
        }
        bc.emit(encodedContext);
        bc.lastResultReg = rd;
    }

    private static Node unwrapSingleFileTestOperand(Node operand) {
        while (operand instanceof ListNode list && list.elements.size() == 1) {
            operand = list.elements.getFirst();
        }
        return operand;
    }

    private static boolean isFileTestOperatorNode(Node node) {
        return node instanceof OperatorNode operator
                && operator.operator.length() == 2
                && operator.operator.charAt(0) == '-';
    }

    private static Node collectStackedFileTests(
            OperatorNode node, List<String> operators) {
        Node operand = unwrapSingleFileTestOperand(node.operand);
        if (isFileTestOperatorNode(operand)) {
            operand = collectStackedFileTests((OperatorNode) operand, operators);
        }
        operators.add(node.operator);
        return operand;
    }

    private static void emitStackedFileTestsOnLastHandle(
            BytecodeCompiler bc, OperatorNode node) {
        List<String> operators = new ArrayList<>();
        collectStackedFileTests(node, operators);
        for (String operator : operators) {
            int rd = bc.allocateOutputRegister();
            int operatorStrIndex = bc.addToStringPool(operator);
            bc.emit(Opcodes.FILETEST_LASTHANDLE);
            bc.emitReg(rd);
            bc.emit(operatorStrIndex);
            bc.lastResultReg = rd;
        }
    }

    private static boolean isStackedFileTestOnLastHandle(OperatorNode node) {
        List<String> operators = new ArrayList<>();
        Node operand = collectStackedFileTests(node, operators);
        return operators.size() > 2
                && operand instanceof IdentifierNode identifier
                && identifier.name.equals("_");
    }

    private static void visitFileTestOp(BytecodeCompiler bc, OperatorNode node, String op) {
        if (isStackedFileTestOnLastHandle(node)) {
            emitStackedFileTestsOnLastHandle(bc, node);
            return;
        }
        boolean isUnderscoreOperand = (node.operand instanceof IdentifierNode)
                && ((IdentifierNode) node.operand).name.equals("_");
        // In a chained file test (for example `-f -e $path`), the inner test
        // populates Perl's stat cache.  The outer test consumes that cache; it
        // must not treat the inner boolean result as a filename.
        boolean isChainedFileTest = node.operand instanceof OperatorNode nestedOp
                && nestedOp.operator.length() == 2
                && nestedOp.operator.charAt(0) == '-';
        // `_` used explicitly by a two-operator chain is a real operand. The
        // outer test operates on the inner result (for example, `-f -d _`).
        // Longer chains ending in `_` were lowered above to cached-stat tests.
        boolean chainedExplicitUnderscore = !op.equals("-l") && isChainedFileTest
                && ((OperatorNode) node.operand).operand instanceof IdentifierNode nestedIdentifier
                && nestedIdentifier.name.equals("_");
        if (isUnderscoreOperand || (isChainedFileTest && !chainedExplicitUnderscore)) {
            int skipPatchPos = -1;
            int rd;
            if (isChainedFileTest) {
                bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                rd = bc.lastResultReg;
                bc.emit(Opcodes.GOTO_IF_FALSE);
                bc.emitReg(rd);
                skipPatchPos = bc.bytecodeSize;
                bc.emitInt(0);
            } else {
                rd = bc.allocateOutputRegister();
            }
            int operatorStrIndex = bc.addToStringPool(op);
            bc.emit(Opcodes.FILETEST_LASTHANDLE);
            bc.emitReg(rd);
            bc.emit(operatorStrIndex);
            if (skipPatchPos >= 0) {
                bc.patchIntOffset(skipPatchPos, bc.bytecodeSize);
            }
            bc.lastResultReg = rd;
        } else {
            bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
            int operandReg = bc.lastResultReg;
            int rd = bc.allocateOutputRegister();
            char testChar = op.charAt(1);
            short opcode = switch (testChar) {
                case 'r' -> Opcodes.FILETEST_R;
                case 'w' -> Opcodes.FILETEST_W;
                case 'x' -> Opcodes.FILETEST_X;
                case 'o' -> Opcodes.FILETEST_O;
                case 'R' -> Opcodes.FILETEST_R_REAL;
                case 'W' -> Opcodes.FILETEST_W_REAL;
                case 'X' -> Opcodes.FILETEST_X_REAL;
                case 'O' -> Opcodes.FILETEST_O_REAL;
                case 'e' -> Opcodes.FILETEST_E;
                case 'z' -> Opcodes.FILETEST_Z;
                case 's' -> Opcodes.FILETEST_S;
                case 'f' -> Opcodes.FILETEST_F;
                case 'd' -> Opcodes.FILETEST_D;
                case 'l' -> Opcodes.FILETEST_L;
                case 'p' -> Opcodes.FILETEST_P;
                case 'S' -> Opcodes.FILETEST_S_UPPER;
                case 'b' -> Opcodes.FILETEST_B;
                case 'c' -> Opcodes.FILETEST_C;
                case 't' -> Opcodes.FILETEST_T;
                case 'u' -> Opcodes.FILETEST_U;
                case 'g' -> Opcodes.FILETEST_G;
                case 'k' -> Opcodes.FILETEST_K;
                case 'T' -> Opcodes.FILETEST_T_UPPER;
                case 'B' -> Opcodes.FILETEST_B_UPPER;
                case 'M' -> Opcodes.FILETEST_M;
                case 'A' -> Opcodes.FILETEST_A;
                case 'C' -> Opcodes.FILETEST_C_UPPER;
                default -> {
                    bc.throwCompilerException("Unsupported file test operator: " + op);
                    yield -1;
                }
            };
            bc.emit(opcode);
            bc.emitReg(rd);
            bc.emitReg(operandReg);
            bc.lastResultReg = rd;
        }
    }

    private static void visitIncrDecr(BytecodeCompiler bc, OperatorNode node, String op) {
        boolean isPostfix = op.endsWith("postfix");
        boolean isIncrement = op.startsWith("++");
        short autoOpcode = bc.isIntegerEnabled()
                ? (isIncrement
                        ? (isPostfix ? Opcodes.INTEGER_POST_AUTOINCREMENT : Opcodes.INTEGER_PRE_AUTOINCREMENT)
                        : (isPostfix ? Opcodes.INTEGER_POST_AUTODECREMENT : Opcodes.INTEGER_PRE_AUTODECREMENT))
                : (isIncrement
                        ? (isPostfix ? Opcodes.POST_AUTOINCREMENT : Opcodes.PRE_AUTOINCREMENT)
                        : (isPostfix ? Opcodes.POST_AUTODECREMENT : Opcodes.PRE_AUTODECREMENT));
        Node operand = node.operand;
        while (operand instanceof ListNode list && list.elements.size() == 1) {
            operand = list.elements.getFirst();
        }
        if (operand == null) {
            bc.throwCompilerException("Increment/decrement operator requires operand");
            return;
        }
        if (operand instanceof IdentifierNode) {
            String varName = ((IdentifierNode) operand).name;
            if (bc.hasVariable(varName)) {
                int varReg = bc.getVariableRegister(varName);
                if (isPostfix) {
                    int resultReg = bc.allocateRegister();
                    bc.emit(autoOpcode);
                    bc.emitReg(resultReg);
                    bc.emitReg(varReg);
                    bc.lastResultReg = resultReg;
                } else {
                    bc.emit(autoOpcode);
                    bc.emitReg(varReg);
                    bc.lastResultReg = varReg;
                }
                return;
            }
        }
        if (operand instanceof BinaryOperatorNode arrayAccess
                && arrayAccess.operator.equals("[")
                && arrayAccess.left instanceof OperatorNode arrayVariable
                && arrayVariable.operator.equals("$")
                && arrayVariable.operand instanceof IdentifierNode) {
            // Incrementing an array element needs the ordinary element proxy.
            // The local-lvalue fetch also deletes a tied slot before fetching,
            // which incorrectly requires the optional tie-array EXISTS method.
            bc.compileNode(operand, -1, RuntimeContextType.SCALAR);
        } else {
            bc.compileNode(operand, -1, RuntimeContextType.LVALUE);
        }
        int operandReg = bc.lastResultReg;
        if (isPostfix) {
            int resultReg = bc.allocateRegister();
            bc.emit(autoOpcode);
            bc.emitReg(resultReg);
            bc.emitReg(operandReg);
            bc.lastResultReg = resultReg;
        } else {
            bc.emit(autoOpcode);
            bc.emitReg(operandReg);
            bc.lastResultReg = operandReg;
        }
    }

    public static void visitOperator(BytecodeCompiler bytecodeCompiler, OperatorNode node) {
        bytecodeCompiler.currentTokenIndex = node.getIndex();
        String op = node.operator;

        switch (op) {
            case "await" -> {
                bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                int futureReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emitWithToken(Opcodes.AWAIT, node.getIndex());
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(futureReg);
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
                bytecodeCompiler.lastResultReg = rd;
                return;
            }
            // Variable declarations and references
            case "my", "our", "local", "state" -> { bytecodeCompiler.compileVariableDeclaration(node, op); return; }
            case "$", "@", "%", "*", "&", "\\" -> { bytecodeCompiler.compileVariableReference(node, op); return; }

            // Simple unary ops (dispatchOperator)
            case "not", "!" -> emitLogicalNot(bytecodeCompiler, node,
                    bytecodeCompiler.isNoOverloadingEnabled() ? Opcodes.NOT_NO_OVERLOAD : Opcodes.NOT);
            case "~" -> {
                Object integerAnnotation = node.getAnnotation("useInteger");
                boolean useInteger = integerAnnotation instanceof Boolean value
                        ? value : bytecodeCompiler.isIntegerEnabled();
                emitSimpleUnaryScalar(bytecodeCompiler, node,
                        useInteger ? Opcodes.INTEGER_BITWISE_NOT : Opcodes.BITWISE_NOT);
            }
            case "binary~" -> {
                Object integerAnnotation = node.getAnnotation("useInteger");
                boolean useInteger = integerAnnotation instanceof Boolean value
                        ? value : bytecodeCompiler.isIntegerEnabled();
                emitSimpleUnaryScalar(bytecodeCompiler, node,
                        useInteger ? Opcodes.INTEGER_BITWISE_NOT : Opcodes.BITWISE_NOT_BINARY);
            }
            case "~." -> emitSimpleUnaryScalar(bytecodeCompiler, node, Opcodes.BITWISE_NOT_STRING);
            case "defined" -> visitDefined(bytecodeCompiler, node);
            case "lock" -> {
                if (node.operand == null
                        || (node.operand instanceof ListNode arguments
                        && arguments.elements.isEmpty())) {
                    bytecodeCompiler.throwCompilerException("Not enough arguments for lock");
                }
                bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                int valueReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.LOCK);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(valueReg);
                bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "wantarray" -> { int rd = bytecodeCompiler.allocateOutputRegister(); bytecodeCompiler.emit(Opcodes.WANTARRAY); bytecodeCompiler.emitReg(rd); bytecodeCompiler.emitReg(2); bytecodeCompiler.lastResultReg = rd; }
            case "time" -> { int rd = bytecodeCompiler.allocateOutputRegister(); bytecodeCompiler.emit(Opcodes.TIME_OP); bytecodeCompiler.emitReg(rd); bytecodeCompiler.lastResultReg = rd; }
            case "wait" -> { int rd = bytecodeCompiler.allocateOutputRegister(); bytecodeCompiler.emit(Opcodes.WAIT_OP); bytecodeCompiler.emitReg(rd); bytecodeCompiler.lastResultReg = rd; }
            case "fork" -> { int rd = bytecodeCompiler.allocateOutputRegister(); bytecodeCompiler.emitWithToken(Opcodes.FORK, node.getIndex()); bytecodeCompiler.emitReg(rd); bytecodeCompiler.lastResultReg = rd; }
            case "getppid" -> { int rd = bytecodeCompiler.allocateOutputRegister(); bytecodeCompiler.emitWithToken(Opcodes.GETPPID, node.getIndex()); bytecodeCompiler.emitReg(rd); bytecodeCompiler.lastResultReg = rd; }
            case "open" -> visitOpen(bytecodeCompiler, node);
            case "matchRegex" -> visitMatchRegex(bytecodeCompiler, node);
            case "regexCallback" -> {
                bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                int codeReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.REGEX_CALLBACK);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(codeReg);
                bytecodeCompiler.emit(bytecodeCompiler.addToStringPool(
                        (String) node.getAnnotation("regexCallbackKind")));
                bytecodeCompiler.emit(bytecodeCompiler.addToStringPool(
                        (String) node.getAnnotation("regexCallbackPackage")));
                bytecodeCompiler.emit(bytecodeCompiler.addToStringPool(
                        (String) node.getAnnotation("regexCallbackSource")));
                bytecodeCompiler.emit(Boolean.TRUE.equals(node.getAnnotation(
                        "regexCallbackUninitializedWarningsEnabled")) ? 1 : 0);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "regexTemplate" -> {
                bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.LIST);
                int partsReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.REGEX_TEMPLATE);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(partsReg);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "replaceRegex" -> visitReplaceRegex(bytecodeCompiler, node);
            case "substr" -> visitSubstr(bytecodeCompiler, node);
            case "chomp" -> visitChomp(bytecodeCompiler, node);
            case "sprintf" -> visitSprintf(bytecodeCompiler, node);
            case "exists" -> CompileExistsDelete.visitExists(bytecodeCompiler, node);
            case "delete" -> CompileExistsDelete.visitDelete(bytecodeCompiler, node);
            case "delete_local" -> CompileExistsDelete.visitDeleteLocal(bytecodeCompiler, node);
            case "die", "warn" -> visitDieWarn(bytecodeCompiler, node, op);

            // Pop/shift
            case "pop" -> visitPopShiftOp(bytecodeCompiler, node, Opcodes.ARRAY_POP);
            case "shift" -> visitPopShiftOp(bytecodeCompiler, node, Opcodes.ARRAY_SHIFT);

            // Simple unary ops with default operand
            case "int" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.INT);
            case "log" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.LOG);
            case "sqrt" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.SQRT);
            case "cos" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.COS);
            case "sin" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.SIN);
            case "exp" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.EXP);
            case "abs" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.ABS);
            case "integerBitwiseNot" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.INTEGER_BITWISE_NOT);
            case "ord" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, bytecodeCompiler.isBytesEnabled() ? Opcodes.ORD_BYTES : Opcodes.ORD);
            case "ordBytes" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.ORD_BYTES);
            case "oct" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.OCT);
            case "hex" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.HEX);
            case "srand" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.SRAND);
            case "chr" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, bytecodeCompiler.isBytesEnabled() ? Opcodes.CHR_BYTES : Opcodes.CHR);
            case "chrBytes" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.CHR_BYTES);
            case "lengthBytes" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.LENGTH_BYTES);
            case "quotemeta" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node,
                    bytecodeCompiler.symbolTable.isFeatureCategoryEnabled("unicode_strings")
                            ? Opcodes.QUOTEMETA_UNICODE : Opcodes.QUOTEMETA);
            case "fc" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node,
                    selectCaseOpcode(bytecodeCompiler, Opcodes.FC, Opcodes.FC_BYTES, Opcodes.FC_UNICODE));
            case "lc" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node,
                    selectCaseOpcode(bytecodeCompiler, Opcodes.LC, Opcodes.LC_BYTES, Opcodes.LC_UNICODE));
            case "lcfirst" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node,
                    selectCaseOpcode(bytecodeCompiler, Opcodes.LCFIRST, Opcodes.LCFIRST_BYTES, Opcodes.LCFIRST_UNICODE));
            case "uc" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node,
                    selectCaseOpcode(bytecodeCompiler, Opcodes.UC, Opcodes.UC_BYTES, Opcodes.UC_UNICODE));
            case "ucfirst" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node,
                    selectCaseOpcode(bytecodeCompiler, Opcodes.UCFIRST, Opcodes.UCFIRST_BYTES, Opcodes.UCFIRST_UNICODE));
            case "tell" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.TELL);
            case "rmdir" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.RMDIR);
            case "closedir" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.CLOSEDIR);
            case "rewinddir" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.REWINDDIR);
            case "telldir" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.TELLDIR);
            case "chdir" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.CHDIR);
            case "exit" -> visitSimpleUnaryWithDefault(bytecodeCompiler, node, Opcodes.EXIT);

            // Generic list ops
            case "chmod" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.CHMOD);
            case "unlink" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.UNLINK);
            case "utime" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.UTIME);
            case "rename" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.RENAME);
            case "link" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.LINK);
            case "readlink" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.READLINK);
            case "umask" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.UMASK);
            case "getc" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETC);
            case "fileno" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.FILENO);
            case "qx" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.QX);
            case "system" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SYSTEM);
            case "kill" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.KILL);
            case "gethostbyname" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETHOSTBYNAME);
            case "caller" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.CALLER);
            case "pack" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.PACK);
            case "unpack" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.UNPACK);
            case "vec" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.VEC);
            case "localtime" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.LOCALTIME);
            case "gmtime" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GMTIME);
            case "reset" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.RESET);
            case "times" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.TIMES);
            case "crypt" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.CRYPT);
            case "close" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.CLOSE);
            case "binmode" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.BINMODE);
            case "seek" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SEEK);
            case "eof" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.EOF_OP);
            case "sysread" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SYSREAD);
            case "syswrite" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SYSWRITE);
            case "sysopen" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SYSOPEN);
            case "socket" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SOCKET);
            case "bind" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.BIND);
            case "connect" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.CONNECT);
            case "send" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SEND);
            case "recv" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.RECV);
            case "shutdown" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SHUTDOWN);
            case "listen" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.LISTEN);
            case "pipe" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.PIPE);
            case "socketpair" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SOCKETPAIR);
            case "getsockname" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETSOCKNAME);
            case "getpeername" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPEERNAME);
            case "write" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.WRITE);
            case "formline" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.FORMLINE);
            case "printf" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.PRINTF);
            case "accept" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.ACCEPT);
            case "sysseek" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SYSSEEK);
            case "truncate" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.TRUNCATE);
            case "flock" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.FLOCK);
            case "syscall" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SYSCALL);
            case "read" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.READ);
            case "chown" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.CHOWN);
            case "waitpid" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.WAITPID);
            case "setsockopt" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETSOCKOPT);
            case "getsockopt" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETSOCKOPT);
            case "getpgrp" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPGRP);
            case "setpgrp" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETPGRP);
            case "getpriority" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPRIORITY);
            case "setpriority" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETPRIORITY);
            case "symlink" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SYMLINK);
            case "chroot" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.CHROOT);
            case "mkdir" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.MKDIR);
            case "semctl" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SEMCTL);
            case "semget" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SEMGET);
            case "semop" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SEMOP);
            case "msgget" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.MSGGET);
            case "msgsnd" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.MSGSND);
            case "msgrcv" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.MSGRCV);
            case "msgctl" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.MSGCTL);
            case "shmget" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SHMGET);
            case "shmread" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SHMREAD);
            case "shmwrite" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SHMWRITE);
            case "shmctl" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SHMCTL);
            case "exec" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.EXEC);
            case "fcntl" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.FCNTL);
            case "ioctl" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.IOCTL);
            case "getpwent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPWENT);
            case "setpwent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETPWENT);
            case "endpwent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.ENDPWENT);
            case "getlogin" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETLOGIN);
            case "getpwnam" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPWNAM);
            case "getpwuid" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPWUID);
            case "getgrnam" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETGRNAM);
            case "getgrgid" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETGRGID);
            case "getgrent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETGRENT);
            case "setgrent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETGRENT);
            case "endgrent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.ENDGRENT);
            case "gethostbyaddr" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETHOSTBYADDR);
            case "getservbyname" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETSERVBYNAME);
            case "getservbyport" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETSERVBYPORT);
            case "getprotobyname" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPROTOBYNAME);
            case "getprotobynumber" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPROTOBYNUMBER);
            case "endhostent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.ENDHOSTENT);
            case "endnetent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.ENDNETENT);
            case "endprotoent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.ENDPROTOENT);
            case "endservent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.ENDSERVENT);
            case "gethostent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETHOSTENT);
            case "getnetbyaddr" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETNETBYADDR);
            case "getnetbyname" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETNETBYNAME);
            case "getnetent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETNETENT);
            case "getprotoent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETPROTOENT);
            case "getservent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.GETSERVENT);
            case "sethostent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETHOSTENT);
            case "setnetent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETNETENT);
            case "setprotoent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETPROTOENT);
            case "setservent" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SETSERVENT);
            case "opendir" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.OPENDIR);
            case "readdir" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.READDIR);
            case "seekdir" -> visitGenericListOpCase(bytecodeCompiler, node, Opcodes.SEEKDIR);

            // File test operators
            case "-r", "-w", "-x", "-o", "-R", "-W", "-X", "-O", "-e", "-z", "-s", "-f", "-d", "-l",
                 "-p", "-S", "-b", "-c", "-t", "-u", "-g", "-k", "-T", "-B", "-M", "-A", "-C" -> visitFileTestOp(bytecodeCompiler, node, op);

            // Main operators
            case "scalar" -> {
                if (node.operand != null) {
                    int operandContext = bytecodeCompiler.currentCallContext == RuntimeContextType.LVALUE
                            ? RuntimeContextType.LVALUE : RuntimeContextType.SCALAR;
                    bytecodeCompiler.compileNode(node.operand, -1, operandContext);
                    int operandReg = bytecodeCompiler.lastResultReg;
                    if (operandContext == RuntimeContextType.LVALUE
                            || node.operand instanceof ListNode) {
                        // A parenthesized expression list in scalar context
                        // evaluates to its final value. ARRAY_SIZE is only
                        // appropriate for aggregate operands such as @array.
                        bytecodeCompiler.lastResultReg = operandReg;
                    } else {
                        int rd = bytecodeCompiler.allocateOutputRegister();
                        bytecodeCompiler.emit(Opcodes.ARRAY_SIZE);
                        bytecodeCompiler.emitReg(rd);
                        bytecodeCompiler.emitReg(operandReg);
                        bytecodeCompiler.lastResultReg = rd;
                    }
                } else {
                    bytecodeCompiler.throwCompilerException("scalar operator requires an operand");
                }
            }
            case "package", "class" -> {
                if (node.operand instanceof IdentifierNode) {
                    String packageName = ((IdentifierNode) node.operand).name;
                    Boolean isClassAnnotation = (Boolean) node.getAnnotation("isClass");
                    boolean isClass = op.equals("class") || (isClassAnnotation != null && isClassAnnotation);
                    String version = bytecodeCompiler.symbolTable.getPackageVersion(packageName);
                    if (version != null) {
                        String versionVarName = packageName + "::VERSION";
                        GlobalVariable.getGlobalVariable(versionVarName)
                                .set(Version.packageDeclarationVersion(version));
                    }
                    bytecodeCompiler.symbolTable.setCurrentPackage(packageName, isClass);
                    if (isClass) ClassRegistry.registerClass(packageName);
                    // Always emit PUSH_PACKAGE so the runtime tracker is restored when
                    // the enclosing block/sub/file exits. Perl 5's `package Foo;` is
                    // lexically scoped; the `isScoped` annotation used to distinguish
                    // `package Foo { BLOCK }` but bare `package Foo;` is equally scoped.
                    int nameIdx = bytecodeCompiler.addToStringPool(packageName);
                    bytecodeCompiler.emit(Opcodes.PUSH_PACKAGE);
                    bytecodeCompiler.emit(nameIdx);
                    bytecodeCompiler.lastResultReg = -1;
                } else {
                    bytecodeCompiler.throwCompilerException(op + " operator requires an identifier");
                }
            }
            case "say", "print" -> {
                if (node.operand != null) {
                    node.operand.accept(bytecodeCompiler);
                    int rs = bytecodeCompiler.lastResultReg;
                    bytecodeCompiler.emit(op.equals("say") ? Opcodes.SAY : Opcodes.PRINT);
                    bytecodeCompiler.emitReg(rs);
                }
            }
            case "ref" -> {
                if (node.operand == null) {
                    bytecodeCompiler.throwCompilerException("ref requires an argument");
                }
                if (node.operand instanceof ListNode list) {
                    if (list.elements.isEmpty()) bytecodeCompiler.throwCompilerException("ref requires an argument");
                    bytecodeCompiler.compileNode(list.elements.get(0), -1,
                            RuntimeContextType.SCALAR);
                } else {
                    bytecodeCompiler.compileNode(node.operand, -1,
                            RuntimeContextType.SCALAR);
                }
                int argReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.REF);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(argReg);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "prototype" -> {
                if (node.operand == null) {
                    bytecodeCompiler.throwCompilerException("prototype requires an argument");
                }
                if (node.operand instanceof ListNode list) {
                    if (list.elements.isEmpty()) bytecodeCompiler.throwCompilerException("prototype requires an argument");
                    list.elements.get(0).accept(bytecodeCompiler);
                } else {
                    node.operand.accept(bytecodeCompiler);
                }
                int argReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                int packageIdx = bytecodeCompiler.addToStringPool(bytecodeCompiler.getCurrentPackage());
                bytecodeCompiler.emit(Opcodes.PROTOTYPE);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(argReg);
                bytecodeCompiler.emitInt(packageIdx);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "quoteRegex" -> {
                if (node.operand == null || !(node.operand instanceof ListNode)) {
                    bytecodeCompiler.throwCompilerException("quoteRegex requires pattern and flags");
                }
                ListNode operand = (ListNode) node.operand;
                if (operand.elements.size() < 2) {
                    bytecodeCompiler.throwCompilerException("quoteRegex requires pattern and flags");
                }
                String literalPattern = node.getBooleanAnnotation("literalSyntaxValidated")
                        ? null : RegexLiteralAnalyzer.constantString(operand.elements.get(0));
                if (literalPattern != null
                        && operand.elements.get(1) instanceof StringNode literalFlags) {
                    String modifiers = literalFlags.value;
                    if (unicodeStringsImplicitUFlag(bytecodeCompiler) != 0
                            && !modifiers.contains("u")) {
                        modifiers += "u";
                    }
                    try {
                        String diagnosticPattern = RegexLiteralAnalyzer.constantSourceString(
                                operand.elements.get(0));
                        StringParser.validateLiteralNamedCharacters(
                                operand, literalPattern, modifiers,
                                diagnosticPattern == null
                                        ? literalPattern : diagnosticPattern);
                        Object expansions = operand.getAnnotation(
                                StringParser.LEXICAL_NAMED_CHARACTER_EXPANSIONS);
                        if (expansions != null) {
                            node.setAnnotation(
                                    StringParser.LEXICAL_NAMED_CHARACTER_EXPANSIONS,
                                    expansions);
                        }
                    } catch (PerlCompilerException exception) {
                        // Let the runtime regex compiler render a U+ overflow
                        // at evaluation time.  The bytecode compiler's source
                        // map predates #line remapping inside eval strings.
                        if (!StringParser.shouldDeferRegexDiagnostic(
                                exception.getMessage())) {
                            throw PerlCompilerException.withSourceLocation(
                                    node.tokenIndex, exception.getMessage(),
                                    bytecodeCompiler.errorUtil);
                        }
                    }
                }
                // A qr// expression creates a Perl-visible wrapper each time
                // it is evaluated, even when its pattern is a literal. Cache
                // wrappers only for modifiers whose semantics require reuse.
                boolean needsCallsiteCache = false;
                Node flagsNode = operand.elements.get(1);
                if (flagsNode instanceof StringNode) {
                    String flags = ((StringNode) flagsNode).value;
                    needsCallsiteCache |= flags.contains("o") || flags.contains("?");
                }
                operand.elements.get(0).accept(bytecodeCompiler);
                int patternReg = bytecodeCompiler.lastResultReg;
                flagsNode.accept(bytecodeCompiler);
                int flagsReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                int callsiteId = bytecodeCompiler.allocateCallsiteId();
                bytecodeCompiler.emit(Opcodes.QUOTE_REGEX_O);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(patternReg);
                bytecodeCompiler.emitReg(flagsReg);
                bytecodeCompiler.emitReg(needsCallsiteCache
                        ? callsiteId : -callsiteId);
                bytecodeCompiler.emit(unicodeStringsImplicitUFlag(bytecodeCompiler));
                bytecodeCompiler.emit(regexWarningState(node));
                bytecodeCompiler.emit(regexWarningBitsIndex(bytecodeCompiler, node));
                bytecodeCompiler.emit(node.getBooleanAnnotation("syntacticQuoteRegex") ? 2 : 1);
                bytecodeCompiler.emit(namedCharacterExpansionIndex(
                        bytecodeCompiler, node, operand));
                bytecodeCompiler.lastResultReg = rd;
            }
            case "++", "--", "++postfix", "--postfix" -> visitIncrDecr(bytecodeCompiler, node, op);
            case "return" -> {
                // Check if we're inside a defer block - return out of defer is prohibited
                bytecodeCompiler.checkNotInDeferBlock(node.getIndex(), "return");
                // In map/grep blocks, explicit return must use RETURN_NONLOCAL
                // so it propagates as a non-local return to the enclosing subroutine.
                // The regular RETURN opcode is used for implicit end-of-block returns.
                short returnOpcode = bytecodeCompiler.isInMapGrepBlock
                        ? Opcodes.RETURN_NONLOCAL : Opcodes.RETURN;
                boolean hasOperand = !(node.operand == null
                        || (node.operand instanceof ListNode list && list.elements.isEmpty()));
                // A return expression inherits the subroutine's actual calling
                // context.  In an :lvalue sub this must remain dynamic: nested
                // lvalue calls are ordinary rvalues when the outer call is read,
                // but must preserve their lvalue result for assignment.
                boolean inlineEvalReturn = bytecodeCompiler.shouldReturnFromInlineEvalBlock();
                // Inline eval blocks inherit the context of the eval expression,
                // which may differ from the enclosing subroutine's wantarray.
                int returnContext = inlineEvalReturn
                        ? bytecodeCompiler.currentCallContext
                        : RuntimeContextType.RUNTIME;
                if (!hasOperand) {
                    int listReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.CREATE_LIST);
                    bytecodeCompiler.emitReg(listReg);
                    bytecodeCompiler.emit(0);
                    bytecodeCompiler.lastResultReg = listReg;
                } else if (node.operand instanceof ListNode list && list.elements.size() == 1) {
                    Node returnExpression = list.elements.getFirst();
                    Node returnedCall = returnExpression;
                    while (returnedCall instanceof ListNode returnedList
                            && returnedList.elements.size() == 1) {
                        returnedCall = returnedList.elements.getFirst();
                    }
                    returnedCall.setAnnotation("inheritRawCallContext", true);
                    bytecodeCompiler.compileNode(returnExpression, -1, returnContext);
                } else {
                    Node returnedCall = node.operand;
                    while (returnedCall instanceof ListNode returnedList
                            && returnedList.elements.size() == 1) {
                        returnedCall = returnedList.elements.getFirst();
                    }
                    returnedCall.setAnnotation("inheritRawCallContext", true);
                    bytecodeCompiler.compileNode(node.operand, -1, returnContext);
                }
                int exprReg = bytecodeCompiler.lastResultReg;

                if (bytecodeCompiler.symbolTable.isFeatureCategoryEnabled("module_true")) {
                    bytecodeCompiler.emit(Opcodes.MARK_MODULE_TRUE_RETURN);
                }

                if (inlineEvalReturn) {
                    bytecodeCompiler.emitInlineEvalReturn(exprReg);
                    break;
                }

                if (bytecodeCompiler.hasTryFinallyReturnTarget()) {
                    bytecodeCompiler.emitTryFinallyReturn(exprReg);
                    bytecodeCompiler.lastResultReg = -1;
                    break;
                }

                // Explicit 'return' bypasses the normal block-end cleanup.
                // Use return-specific cleanup opcodes so the returned register remains
                // readable by RETURN while lexical owner counts are still released.
                exprReg = bytecodeCompiler.separateReturnRegister(exprReg);
                bytecodeCompiler.emit(Opcodes.PREPARE_SCOPE_RETURN);
                bytecodeCompiler.emitReg(exprReg);
                java.util.List<Integer> scalarIdxs = bytecodeCompiler.myScalarCleanupIndicesInScope(0);
                for (int idx : scalarIdxs) {
                    bytecodeCompiler.emit(Opcodes.RETURN_SCOPE_CLEANUP);
                    bytecodeCompiler.emitReg(idx);
                    bytecodeCompiler.emitReg(exprReg);
                }
                java.util.List<Integer> hashIdxs = bytecodeCompiler.myHashCleanupIndicesInScope(0);
                for (int idx : hashIdxs) {
                    bytecodeCompiler.emit(Opcodes.RETURN_SCOPE_CLEANUP_HASH);
                    bytecodeCompiler.emitReg(idx);
                    bytecodeCompiler.emitReg(exprReg);
                }
                java.util.List<Integer> arrayIdxs = bytecodeCompiler.myArrayCleanupIndicesInScope(0);
                for (int idx : arrayIdxs) {
                    bytecodeCompiler.emit(Opcodes.RETURN_SCOPE_CLEANUP_ARRAY);
                    bytecodeCompiler.emitReg(idx);
                    bytecodeCompiler.emitReg(exprReg);
                }

                bytecodeCompiler.emitWithToken(returnOpcode, node.getIndex());
                bytecodeCompiler.emitReg(exprReg);
                bytecodeCompiler.lastResultReg = -1;
            }
            case "last", "next", "redo" -> {
                // Check if we're inside a defer block - control flow out of defer is prohibited
                bytecodeCompiler.checkNotInDeferBlock(node.getIndex(), op);
                bytecodeCompiler.handleLoopControlOperator(node, op);
                bytecodeCompiler.lastResultReg = -1;
            }
            case "rand" -> {
                int rd = bytecodeCompiler.allocateOutputRegister();
                if (node.operand != null
                        && !(node.operand instanceof ListNode listNode && listNode.elements.isEmpty())) {
                    compileScalarOperand(bytecodeCompiler, node, "rand");
                    int maxReg = bytecodeCompiler.lastResultReg;
                    bytecodeCompiler.emit(Opcodes.RAND);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(maxReg);
                } else {
                    int oneReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.LOAD_INT);
                    bytecodeCompiler.emitReg(oneReg);
                    bytecodeCompiler.emitInt(1);
                    bytecodeCompiler.emit(Opcodes.RAND);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(oneReg);
                }
                bytecodeCompiler.lastResultReg = rd;
            }
            case "sleep" -> {
                int rd = bytecodeCompiler.allocateOutputRegister();
                if (node.operand != null) {
                    node.operand.accept(bytecodeCompiler);
                    int secondsReg = bytecodeCompiler.lastResultReg;
                    bytecodeCompiler.emit(Opcodes.SLEEP_OP);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(secondsReg);
                } else {
                    int maxReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.LOAD_INT);
                    bytecodeCompiler.emitReg(maxReg);
                    bytecodeCompiler.emitInt(Integer.MAX_VALUE);
                    bytecodeCompiler.emit(Opcodes.SLEEP_OP);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(maxReg);
                }
                bytecodeCompiler.lastResultReg = rd;
            }
            case "alarm" -> {
                int rd = bytecodeCompiler.allocateOutputRegister();
                if (node.operand != null) {
                    node.operand.accept(bytecodeCompiler);
                    int argReg = bytecodeCompiler.lastResultReg;
                    bytecodeCompiler.emit(Opcodes.ALARM_OP);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(argReg);
                } else {
                    int zeroReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.LOAD_INT);
                    bytecodeCompiler.emitReg(zeroReg);
                    bytecodeCompiler.emitInt(0);
                    bytecodeCompiler.emit(Opcodes.ALARM_OP);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(zeroReg);
                }
                bytecodeCompiler.lastResultReg = rd;
            }
            case "study" -> {
                if (node.operand != null) {
                    node.operand.accept(bytecodeCompiler);
                    int operandReg = bytecodeCompiler.lastResultReg;
                    int ignoredReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.DEFINED);
                    bytecodeCompiler.emitReg(ignoredReg);
                    bytecodeCompiler.emitReg(operandReg);
                }
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.LOAD_INT);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitInt(1);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "require" -> {
                bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                int operandReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.REQUIRE);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(operandReg);
                bytecodeCompiler.emitInt(node.getBooleanAnnotation("requireFileScope") ? 1 : 0);
                int callSiteLine = bytecodeCompiler.errorUtil == null
                        ? 0
                        : bytecodeCompiler.errorUtil
                                .getSourceLocationAccurate(node.tokenIndex).lineNumber();
                bytecodeCompiler.emitInt(callSiteLine);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "pos" -> {
                String aggregate = posAggregateOperand(node.operand);
                if (aggregate != null) {
                    bytecodeCompiler.throwCompilerException(
                            "Can't modify " + aggregate + " dereference in match position");
                }
                bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                int operandReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                bytecodeCompiler.emit(Opcodes.POS);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(operandReg);
                bytecodeCompiler.emit(bytecodeCompiler.isBytesEnabled() ? 1 : 0);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "index", "rindex" -> {
                if (node.operand instanceof ListNode args) {
                    if (args.elements.isEmpty()) bytecodeCompiler.throwCompilerException("Not enough arguments for " + op);
                    bytecodeCompiler.compileNode(args.elements.get(0), -1, RuntimeContextType.SCALAR);
                    int strReg = bytecodeCompiler.lastResultReg;
                    if (args.elements.size() < 2) bytecodeCompiler.throwCompilerException("Not enough arguments for " + op);
                    bytecodeCompiler.compileNode(args.elements.get(1), -1, RuntimeContextType.SCALAR);
                    int substrReg = bytecodeCompiler.lastResultReg;
                    int posReg;
                    if (args.elements.size() >= 3) {
                        bytecodeCompiler.compileNode(args.elements.get(2), -1, RuntimeContextType.SCALAR);
                        posReg = bytecodeCompiler.lastResultReg;
                    } else {
                        posReg = bytecodeCompiler.allocateRegister();
                        bytecodeCompiler.emit(Opcodes.LOAD_UNDEF);
                        bytecodeCompiler.emitReg(posReg);
                    }
                    int rd = bytecodeCompiler.allocateOutputRegister();
                    bytecodeCompiler.emit(op.equals("index") ? Opcodes.INDEX : Opcodes.RINDEX);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(strReg);
                    bytecodeCompiler.emitReg(substrReg);
                    bytecodeCompiler.emitReg(posReg);
                    bytecodeCompiler.lastResultReg = rd;
                } else {
                    bytecodeCompiler.throwCompilerException(op + " requires a list of arguments");
                }
            }
            case "stat", "lstat" -> {
                boolean isUnderscoreOperand = (node.operand instanceof IdentifierNode)
                        && ((IdentifierNode) node.operand).name.equals("_");
                if (isUnderscoreOperand) {
                    int rd = bytecodeCompiler.allocateOutputRegister();
                    bytecodeCompiler.emit(op.equals("stat") ? Opcodes.STAT_LASTHANDLE : Opcodes.LSTAT_LASTHANDLE);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
                    bytecodeCompiler.lastResultReg = rd;
                } else {
                    int outerContext = bytecodeCompiler.currentCallContext;
                    bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                    int operandReg = bytecodeCompiler.lastResultReg;
                    int rd = bytecodeCompiler.allocateOutputRegister();
                    bytecodeCompiler.emit(op.equals("stat") ? Opcodes.STAT : Opcodes.LSTAT);
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(operandReg);
                    bytecodeCompiler.emit(outerContext);
                    bytecodeCompiler.lastResultReg = rd;
                }
            }
            case "eval", "evalbytes" -> {
                if (node.operand != null) {
                    int evalSiteRegexDebugFlags = node instanceof EvalOperatorNode evalNode
                            ? evalNode.getSymbolTable().getLexicalRegexDebugFlags()
                            : bytecodeCompiler.symbolTable.getLexicalRegexDebugFlags();
                    node.operand.accept(bytecodeCompiler);
                    int stringReg = bytecodeCompiler.lastResultReg;
                    int rd = bytecodeCompiler.allocateOutputRegister();
                    int evalSiteIndex = bytecodeCompiler.evalSiteRegistries.size();
                    bytecodeCompiler.evalSiteRegistries.add(bytecodeCompiler.symbolTable.getVisibleVariableRegistry());
                    bytecodeCompiler.evalSiteLexicalSubroutineBindings.add(
                            node instanceof EvalOperatorNode evalNode
                                    ? evalNode.getSymbolTable().getVisibleLexicalSubroutineBindings()
                                    : Map.of());
                    bytecodeCompiler.evalSiteParserKeywordPlugins.add(
                            node instanceof EvalOperatorNode evalNode
                                    ? evalNode.getSymbolTable().getVisibleParserKeywordPlugins()
                                    : Map.of());
                    bytecodeCompiler.evalSitePragmaFlags.add(new int[]{
                            bytecodeCompiler.symbolTable.strictOptionsStack.peek(),
                            bytecodeCompiler.symbolTable.featureFlagsStack.peek(),
                            op.equals("evalbytes") ? 1 : 0,
                            bytecodeCompiler.addToStringPool(
                                    bytecodeCompiler.symbolTable.getWarningBitsString()),
                            evalSiteRegexDebugFlags,
                            node instanceof EvalOperatorNode evalNode
                                    && evalNode.getSymbolTable()
                                            .isFeatureCategoryEnabled("enhanced_xx") ? 1 : 0,
                            node instanceof EvalOperatorNode evalNode
                                    ? evalNode.getSymbolTable().getSyntaxKeywordTryOptionsMask()
                                    : bytecodeCompiler.symbolTable.getSyntaxKeywordTryOptionsMask()
                    });
                    bytecodeCompiler.emitWithToken(Opcodes.EVAL_STRING, node.getIndex());
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(stringReg);
                    bytecodeCompiler.emit(bytecodeCompiler.currentCallContext);
                    bytecodeCompiler.emit(evalSiteIndex);
                    bytecodeCompiler.lastResultReg = rd;
                } else {
                    int undefReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.LOAD_UNDEF);
                    bytecodeCompiler.emitReg(undefReg);
                    bytecodeCompiler.lastResultReg = undefReg;
                }
            }
            case "select" -> {
                int rd = bytecodeCompiler.allocateOutputRegister();
                boolean hasArgs = node.operand instanceof ListNode ln && !ln.elements.isEmpty();
                if (hasArgs) {
                    bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.LIST);
                    int listReg = bytecodeCompiler.lastResultReg;
                    bytecodeCompiler.emitWithToken(Opcodes.SELECT, node.getIndex());
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(listReg);
                } else {
                    int listReg = bytecodeCompiler.allocateRegister();
                    bytecodeCompiler.emit(Opcodes.CREATE_LIST);
                    bytecodeCompiler.emitReg(listReg);
                    bytecodeCompiler.emit(0);
                    bytecodeCompiler.emitWithToken(Opcodes.SELECT, node.getIndex());
                    bytecodeCompiler.emitReg(rd);
                    bytecodeCompiler.emitReg(listReg);
                }
                bytecodeCompiler.lastResultReg = rd;
            }
            case "undef" -> {
                if (node.operand != null) {
                    Node undefTarget = singleUndefOperand(node.operand);
                    if (undefTarget instanceof OperatorNode ampNode
                            && ampNode.operator.equals("&")
                            && ampNode.operand instanceof OperatorNode dollarNode
                            && dollarNode.operator.equals("$")) {
                        // `undef &$coderef` targets the CV, not a call result.
                        // Keep its RuntimeCode object so a later declaration
                        // through an aliased glob fills saved coderefs in place.
                        bytecodeCompiler.compileNode(dollarNode, -1, RuntimeContextType.SCALAR);
                        int operandReg = bytecodeCompiler.lastResultReg;
                        bytecodeCompiler.emit(Opcodes.UNDEFINE_CODE_REF);
                        bytecodeCompiler.emitReg(operandReg);
                    } else if (undefTarget instanceof OperatorNode ampNode
                            && ampNode.operator.equals("&")
                            && ampNode.operand instanceof IdentifierNode idNode) {
                        String subName = NameNormalizer.normalizeVariableName(
                                idNode.name, bytecodeCompiler.getCurrentPackage());
                        bytecodeCompiler.emit(Opcodes.UNDEFINE_GLOBAL_CODE);
                        bytecodeCompiler.emit(bytecodeCompiler.addToStringPool(subName));
                    } else if (undefTarget instanceof OperatorNode ampNode
                            && ampNode.operator.equals("&")
                            && !(ampNode.operand instanceof IdentifierNode)
                            && !(ampNode.operand instanceof OperatorNode dollarNode
                            && dollarNode.operator.equals("$"))) {
                        // `undef &{EXPR}` first resolves the computed value as
                        // a CODE reference, then clears that CV in place.
                        Node codeRefExpression = ampNode.operand;
                        boolean expressionReturnsCodeRef = codeRefExpression instanceof BinaryOperatorNode assignment
                                && assignment.operator.equals("=")
                                && assignment.right instanceof SubroutineNode;
                        bytecodeCompiler.compileNode(
                                expressionReturnsCodeRef ? codeRefExpression : ampNode,
                                -1, RuntimeContextType.SCALAR);
                        int codeRefReg = bytecodeCompiler.lastResultReg;
                        bytecodeCompiler.emit(Opcodes.UNDEFINE_CODE_REF);
                        bytecodeCompiler.emitReg(codeRefReg);
                    } else if (isScalarUndefTarget(undefTarget)) {
                        compileScalarUndefTarget(bytecodeCompiler, undefTarget);
                        int operandReg = bytecodeCompiler.lastResultReg;
                        // A stash entry is a typeglob: `undef $Pkg::{name}` empties
                        // the whole glob rather than storing undef into it.
                        bytecodeCompiler.emit(Opcodes.UNDEFINE_SCALAR_LVALUE);
                        bytecodeCompiler.emitReg(operandReg);
                    } else {
                        // Container/code-slot targets keep the explicit undefine
                        // path: undef @array, undef %hash, undef *glob, undef &sub.
                        bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.LIST);
                        int operandReg = bytecodeCompiler.lastResultReg;
                        bytecodeCompiler.emit(Opcodes.UNDEFINE_SCALAR);
                        bytecodeCompiler.emitReg(operandReg);
                    }
                }
                int undefReg = bytecodeCompiler.allocateRegister();
                if (bytecodeCompiler.currentCallContext == RuntimeContextType.LIST) {
                    // In LIST context, emit the cached read-only undef so
                    // `for my $i (@a, undef, @b) { ++$i }` throws at the undef
                    // slot. See BytecodeCompiler.visit(NumberNode) for the
                    // symmetric integer treatment. Fixes op/for.t 130-133.
                    int constIdx = bytecodeCompiler.addToConstantPool(RuntimeScalarCache.scalarUndef);
                    bytecodeCompiler.emit(Opcodes.LOAD_CONST);
                    bytecodeCompiler.emitReg(undefReg);
                    bytecodeCompiler.emit(constIdx);
                } else if (bytecodeCompiler.currentCallContext == RuntimeContextType.LVALUE_LIST) {
                    bytecodeCompiler.emit(Opcodes.LOAD_UNDEF_READONLY);
                    bytecodeCompiler.emitReg(undefReg);
                } else {
                    bytecodeCompiler.emit(Opcodes.LOAD_UNDEF);
                    bytecodeCompiler.emitReg(undefReg);
                }
                bytecodeCompiler.lastResultReg = undefReg;
            }
            case "unaryMinus" -> {
                bytecodeCompiler.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                int operandReg = bytecodeCompiler.lastResultReg;
                int rd = bytecodeCompiler.allocateOutputRegister();
                Object integerAnnotation = node.getAnnotation("useInteger");
                boolean useInteger = integerAnnotation instanceof Boolean value
                        ? value : bytecodeCompiler.isIntegerEnabled();
                bytecodeCompiler.emit(useInteger ? Opcodes.INTEGER_NEGATE
                        : bytecodeCompiler.isNoOverloadingEnabled() ? Opcodes.NEG_NO_OVERLOAD
                        : (bytecodeCompiler.isUninitializedWarningsEnabled()
                            ? Opcodes.NEG_SCALAR_WARN : Opcodes.NEG_SCALAR));
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emitReg(operandReg);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "splice" -> visitSplice(bytecodeCompiler, node);
            case "reverse" -> visitReverse(bytecodeCompiler, node);
            case "keys" -> visitKeys(bytecodeCompiler, node);
            case "chop" -> visitChop(bytecodeCompiler, node);
            case "values" -> visitValues(bytecodeCompiler, node);
            case "$#" -> visitArrayLastIndex(bytecodeCompiler, node);
            case "length" -> visitLength(bytecodeCompiler, node);
            case "<>" -> visitDiamond(bytecodeCompiler, node);
            case "+" -> { if (node.operand != null) node.operand.accept(bytecodeCompiler); else bytecodeCompiler.throwCompilerException("unary + operator requires an operand"); }
            case "tr", "y" -> visitTransliterate(bytecodeCompiler, node);
            case "tie", "untie", "tied" -> visitTie(bytecodeCompiler, node, op);
            case "atan2" -> visitAtan2(bytecodeCompiler, node);
            case "each" -> visitEach(bytecodeCompiler, node);
            case "glob" -> visitGlob(bytecodeCompiler, node);
            case "doFile" -> visitDoFile(bytecodeCompiler, node);
            case "goto" -> visitGoto(bytecodeCompiler, node);
            case "__SUB__" -> {
                int rd = bytecodeCompiler.allocateOutputRegister();
                int nameIdx = bytecodeCompiler.addToStringPool("__SUB__");
                bytecodeCompiler.emit(Opcodes.LOAD_GLOBAL_CODE);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emit(nameIdx);
                bytecodeCompiler.lastResultReg = rd;
            }
            case "__CLASS__" -> {
                int rd = bytecodeCompiler.allocateOutputRegister();
                int nameIdx = bytecodeCompiler.addToStringPool("__CLASS__");
                bytecodeCompiler.emit(Opcodes.LOAD_GLOBAL_CODE);
                bytecodeCompiler.emitReg(rd);
                bytecodeCompiler.emit(nameIdx);
                bytecodeCompiler.lastResultReg = rd;
            }
            default -> bytecodeCompiler.throwCompilerException("Unsupported operator: " + op);
        }
    }

    private static void visitSplice(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode)) bc.throwCompilerException("splice requires array and arguments");
        ListNode list = (ListNode) node.operand;
        if (list.elements.isEmpty() || !(list.elements.get(0) instanceof OperatorNode)) bc.throwCompilerException("splice requires array variable");
        OperatorNode arrayOp = (OperatorNode) list.elements.get(0);
        if (!arrayOp.operator.equals("@")) bc.throwCompilerException("splice requires array variable: splice @array, ...");
        int arrayReg = resolveArrayOperand(bc, new OperatorNode("splice", arrayOp, node.tokenIndex), "splice");
        List<Integer> argRegs = new ArrayList<>();
        // Compile splice arguments in LIST context so replacement values
        // (after offset and length) are properly flattened.
        int savedCtx = bc.currentCallContext;
        bc.currentCallContext = RuntimeContextType.LIST;
        for (int i = 1; i < list.elements.size(); i++) { list.elements.get(i).accept(bc); argRegs.add(bc.lastResultReg); }
        bc.currentCallContext = savedCtx;
        int argsListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST); bc.emitReg(argsListReg); bc.emit(argRegs.size());
        for (int argReg : argRegs) bc.emitReg(argReg);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.SPLICE); bc.emitReg(rd); bc.emitReg(arrayReg); bc.emitReg(argsListReg); bc.emit(savedCtx);
        bc.lastResultReg = rd;
    }

    private static void visitReverse(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null || !(node.operand instanceof ListNode)) bc.throwCompilerException("reverse requires arguments");
        ListNode list = (ListNode) node.operand;
        List<Integer> argRegs = new ArrayList<>();
        // reverse has prototype (@): its operands are always evaluated in list
        // context, even when reverse itself is in scalar/string context.  This
        // is observable for list operators such as `reverse sort LIST`.
        for (Node arg : list.elements) {
            bc.compileNode(arg, -1, RuntimeContextType.LIST);
            argRegs.add(bc.lastResultReg);
        }
        int argsListReg = bc.allocateRegister();
        bc.emit(Opcodes.CREATE_LIST); bc.emitReg(argsListReg); bc.emit(argRegs.size());
        for (int argReg : argRegs) bc.emitReg(argReg);
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.REVERSE); bc.emitReg(rd); bc.emitReg(argsListReg); bc.emit(bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitKeys(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null) bc.throwCompilerException("keys requires a hash argument");
        rejectKeyValueHashSliceAggregate(bc, node, "keys");
        markHashDereferenceForRead(node.operand);
        bc.compileNode(node.operand, -1, RuntimeContextType.LIST);
        int hashReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        if (bc.currentCallContext == RuntimeContextType.LVALUE
                || bc.currentCallContext == RuntimeContextType.LVALUE_LIST
                || bc.isCompilingLvalueSubroutine()) {
            bc.emit(Opcodes.KEYS_LVALUE); bc.emitReg(rd); bc.emitReg(hashReg);
            bc.lastResultReg = rd;
            return;
        }
        if (bc.currentCallContext == RuntimeContextType.SCALAR) {
            // A scalar keys result is the hash count. Calling the context-aware
            // runtime path avoids materializing (and then counting) a key list,
            // which is especially important for repeatedly queried empty hashes.
            bc.emit(Opcodes.HASH_KEYS_SCALAR);
            bc.emitReg(rd);
            bc.emitReg(hashReg);
            bc.emit(0);
            bc.lastResultReg = rd;
            return;
        }
        bc.emit(Opcodes.HASH_KEYS); bc.emitReg(rd); bc.emitReg(hashReg);
        // keys is not itself an assignable aggregate.  In the lvalue contexts
        // reached by `keys %h .= ...` and `substr keys %h, ...`, Perl uses its
        // scalar count result rather than passing the key RuntimeArray through
        // to the assignment operator.
        if (bc.currentCallContext == RuntimeContextType.LVALUE) {
            int scalarReg = bc.allocateRegister();
            bc.emit(Opcodes.ARRAY_SIZE); bc.emitReg(scalarReg); bc.emitReg(rd);
            if (bc.currentCallContext == RuntimeContextType.LVALUE) {
                // ARRAY_SIZE may return a RuntimeScalarReadOnly count.  An
                // lvalue consumer such as substr must receive its mutable
                // temporary copy, just as it does for other scalar results.
                int lvalueReg = bc.allocateRegister();
                bc.emit(Opcodes.ALIAS); bc.emitReg(lvalueReg); bc.emitReg(scalarReg);
                bc.lastResultReg = lvalueReg;
            } else {
                bc.lastResultReg = scalarReg;
            }
        } else { bc.lastResultReg = rd; }
    }

    private static void visitChop(BytecodeCompiler bc, OperatorNode node) {
        boolean chopNoArgs = node.operand == null || (node.operand instanceof ListNode && ((ListNode) node.operand).elements.isEmpty());
        int scalarReg;
        if (chopNoArgs) {
            scalarReg = loadDefaultUnderscore(bc);
        } else {
            // Compile operand in LIST context so RuntimeList.chop() handles all elements
            bc.compileNode(node.operand, -1, RuntimeContextType.LIST);
            scalarReg = bc.lastResultReg;
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.CHOP); bc.emitReg(rd); bc.emitReg(scalarReg);
        bc.lastResultReg = rd;
    }

    private static void visitValues(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null) bc.throwCompilerException("values requires a hash argument");
        rejectKeyValueHashSliceAggregate(bc, node, "values");
        markHashDereferenceForRead(node.operand);
        bc.compileNode(node.operand, -1, RuntimeContextType.LIST);
        int hashReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.HASH_VALUES); bc.emitReg(rd); bc.emitReg(hashReg);
        if (bc.currentCallContext == RuntimeContextType.SCALAR) {
            int scalarReg = bc.allocateRegister();
            bc.emit(Opcodes.ARRAY_SIZE); bc.emitReg(scalarReg); bc.emitReg(rd);
            bc.lastResultReg = scalarReg;
        } else { bc.lastResultReg = rd; }
    }

    private static void visitArrayLastIndex(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null) bc.throwCompilerException("$# requires an array argument");
        int arrayReg = -1;
        if (node.operand instanceof OperatorNode operandOp) {
            if (operandOp.operator.equals("@") && operandOp.operand instanceof IdentifierNode) {
                // $#{@array} uses scalar(@array) as a symbolic reference.
                bc.compileNode(operandOp, -1, RuntimeContextType.SCALAR);
                int refReg = bc.lastResultReg;
                arrayReg = bc.allocateRegister();
                if (bc.isStrictRefsEnabled()) { bc.emitWithToken(Opcodes.DEREF_ARRAY, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); }
                else { int pkgIdx = bc.addToStringPool(bc.getCurrentPackage()); bc.emitWithToken(Opcodes.DEREF_ARRAY_NONSTRICT, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); bc.emit(pkgIdx); }
            } else if (operandOp.operator.equals("$")) {
                operandOp.accept(bc); int refReg = bc.lastResultReg;
                arrayReg = bc.allocateRegister();
                if (bc.isStrictRefsEnabled()) { bc.emitWithToken(Opcodes.DEREF_ARRAY, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); }
                else { int pkgIdx = bc.addToStringPool(bc.getCurrentPackage()); bc.emitWithToken(Opcodes.DEREF_ARRAY_NONSTRICT, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); bc.emit(pkgIdx); }
            } else if (operandOp.operator.equals("@")) {
                // `$#{@{...}}` already produces the dereferenced array.
                operandOp.accept(bc);
                arrayReg = bc.lastResultReg;
            } else if (operandOp.operator.equals("\\")) {
                // A reference-producing expression such as `(\my @array)->$#`
                // must be dereferenced before reading its last index.
                operandOp.accept(bc);
                int refReg = bc.lastResultReg;
                arrayReg = bc.allocateRegister();
                if (bc.isStrictRefsEnabled()) { bc.emitWithToken(Opcodes.DEREF_ARRAY, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); }
                else { int pkgIdx = bc.addToStringPool(bc.getCurrentPackage()); bc.emitWithToken(Opcodes.DEREF_ARRAY_NONSTRICT, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); bc.emit(pkgIdx); }
            } else bc.throwCompilerException("$# requires array variable or dereferenced array");
        } else if (node.operand instanceof IdentifierNode) {
            String varName = "@" + ((IdentifierNode) node.operand).name;
            if (bc.hasVariable(varName)) arrayReg = bc.getVariableRegister(varName);
            else {
                arrayReg = bc.allocateRegister();
                int nameIdx = bc.addToStringPool(NameNormalizer.normalizeVariableName(((IdentifierNode) node.operand).name, bc.getCurrentPackage()));
                bc.emit(Opcodes.LOAD_GLOBAL_ARRAY); bc.emitReg(arrayReg); bc.emit(nameIdx);
            }
        } else if (node.operand instanceof BlockNode blockNode) {
            // $#{BLOCK} - evaluate block to get array reference, then get last index
            int savedContext = bc.currentCallContext;
            bc.currentCallContext = RuntimeContextType.SCALAR;
            blockNode.accept(bc);
            bc.currentCallContext = savedContext;
            int refReg = bc.lastResultReg;
            arrayReg = bc.allocateRegister();
            if (bc.isStrictRefsEnabled()) { bc.emitWithToken(Opcodes.DEREF_ARRAY, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); }
            else { int pkgIdx = bc.addToStringPool(bc.getCurrentPackage()); bc.emitWithToken(Opcodes.DEREF_ARRAY_NONSTRICT, node.getIndex()); bc.emitReg(arrayReg); bc.emitReg(refReg); bc.emit(pkgIdx); }
            } else {
                // Postfix $#{...} can refer to an array expression such as
                // `[1..10]->$#*`. Compile the reference expression first,
                // then read its array's last-index cell.
                bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
                int refReg = bc.lastResultReg;
                arrayReg = bc.allocateRegister();
                if (bc.isStrictRefsEnabled()) {
                    bc.emitWithToken(Opcodes.DEREF_ARRAY, node.getIndex());
                    bc.emitReg(arrayReg);
                    bc.emitReg(refReg);
                } else {
                    int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
                    bc.emitWithToken(Opcodes.DEREF_ARRAY_NONSTRICT, node.getIndex());
                    bc.emitReg(arrayReg);
                    bc.emitReg(refReg);
                    bc.emit(pkgIdx);
                }
            }
        // In list context $#array remains an aliasable lvalue. This is required
        // by list repetition and foreach, e.g. for (($#array) x 2), where both
        // repeated values must write through to the array's last-index cell.
        if (bc.currentCallContext == RuntimeContextType.LVALUE
                || RuntimeContextType.isListLike(bc.currentCallContext)) {
            int rd = bc.allocateOutputRegister();
            bc.emit(Opcodes.ARRAY_LAST_INDEX_LVALUE); bc.emitReg(rd); bc.emitReg(arrayReg);
            bc.lastResultReg = rd;
            return;
        }
        // Reading $#array is still an lvalue-capable array operation. In
        // particular, for $#{$undef}, acquiring the size cell completes the
        // pending array autovivification; ARRAY_SIZE would reject the pending
        // rvalue dereference before it can become a real array.
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.ARRAY_LAST_INDEX_LVALUE);
        bc.emitReg(rd);
        bc.emitReg(arrayReg);
        bc.lastResultReg = rd;
    }

    private static void visitLength(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null) bc.throwCompilerException("length requires an argument");
        Node lengthOperand = node.operand;
        if (lengthOperand instanceof ListNode list) {
            if (list.elements.isEmpty()) bc.throwCompilerException("length requires an argument");
            lengthOperand = list.elements.get(0);
        }
        if (lengthOperand instanceof OperatorNode declaration
                && "my".equals(declaration.operator)
                && declaration.operand instanceof OperatorNode aggregate
                && "@".equals(aggregate.operator)
                && aggregate.operand instanceof IdentifierNode identifier) {
            int messageReg = bc.allocateRegister();
            org.perlonjava.runtime.operators.StringOperators.warnLengthOnLexicalArray(identifier.name);
            bc.emit(Opcodes.LOAD_STRING);
            bc.emitReg(messageReg);
            bc.emit(bc.addToStringPool("length() used on @" + identifier.name
                    + " (did you mean \"scalar(@" + identifier.name + ")\"?)"));
            int locationReg = emitLocationString(bc, node);
            bc.emitWithToken(Opcodes.WARN, node.getIndex());
            bc.emitReg(messageReg);
            bc.emitReg(locationReg);
        }
        bc.compileNode(lengthOperand, -1, RuntimeContextType.SCALAR);
        int stringReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister(); bc.emit(bc.isBytesEnabled() ? Opcodes.LENGTH_BYTES : Opcodes.LENGTH_OP); bc.emitReg(rd); bc.emitReg(stringReg);
        bc.lastResultReg = rd;
    }

    private static void visitDiamond(BytecodeCompiler bc, OperatorNode node) {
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
        if (isReadline) {
            bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
            int fhReg = bc.lastResultReg;
            int rd = bc.allocateOutputRegister();
            // Preserve that this READLINE originated from <>/<<>>. The runtime
            // value can be a glob (not merely the empty-string marker), so it
            // cannot reliably infer diamond semantics from the filehandle.
            bc.emit(Opcodes.READLINE); bc.emitReg(rd); bc.emitReg(fhReg);
            int diamondFlags = 0x100;
            if (Boolean.TRUE.equals(node.getAnnotation("doubleDiamond"))) {
                diamondFlags |= 0x200;
            }
            bc.emit(bc.currentCallContext | diamondFlags);
            bc.lastResultReg = rd;
        } else {
            OperatorNode globNode = new OperatorNode("glob", node.operand, node.tokenIndex);
            globNode.id = node.id; globNode.annotations = node.annotations;
            globNode.accept(bc);
        }
    }

    private static void visitTransliterate(BytecodeCompiler bc, OperatorNode node) {
        if (!(node.operand instanceof ListNode)) bc.throwCompilerException("tr operator requires list operand");
        ListNode list = (ListNode) node.operand;
        if (list.elements.size() < 3) bc.throwCompilerException("tr operator requires search, replace, and modifiers");
        // Compile all elements in SCALAR context (matches JVM backend)
        bc.compileNode(list.elements.get(0), -1, RuntimeContextType.SCALAR); int searchReg = bc.lastResultReg;
        bc.compileNode(list.elements.get(1), -1, RuntimeContextType.SCALAR); int replaceReg = bc.lastResultReg;
        bc.compileNode(list.elements.get(2), -1, RuntimeContextType.SCALAR); int modifiersReg = bc.lastResultReg;
        int targetReg;
        if (list.elements.size() > 3 && list.elements.get(3) != null) {
            // Target like ($y = $x) must be compiled in SCALAR context to get the scalar lvalue, not a list
            bc.compileNode(list.elements.get(3), -1, RuntimeContextType.SCALAR);
            targetReg = bc.lastResultReg;
        } else {
            targetReg = bc.allocateRegister();
            int nameIdx = bc.addToStringPool(NameNormalizer.normalizeVariableName("_", bc.getCurrentPackage()));
            bc.emit(Opcodes.LOAD_GLOBAL_SCALAR);
            bc.emitReg(targetReg);
            bc.emit(nameIdx);
        }
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.TR_TRANSLITERATE); bc.emitReg(rd); bc.emitReg(searchReg); bc.emitReg(replaceReg); bc.emitReg(modifiersReg); bc.emitReg(targetReg); bc.emitInt(bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitTie(BytecodeCompiler bc, OperatorNode node, String op) {
        if (node.operand == null) bc.throwCompilerException(op + " requires arguments");
        // Compile operand in LIST context - tie/untie/tied expect a RuntimeList argument
        bc.compileNode(node.operand, -1, RuntimeContextType.LIST); int argsReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        short opcode = switch (op) { case "tie" -> Opcodes.TIE; case "untie" -> Opcodes.UNTIE; case "tied" -> Opcodes.TIED; default -> throw new IllegalStateException("Unexpected operator: " + op); };
        bc.emitWithToken(opcode, node.getIndex()); bc.emitReg(rd); bc.emitReg(argsReg); bc.emit(bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitAtan2(BytecodeCompiler bc, OperatorNode node) {
        if (!(node.operand instanceof ListNode) || ((ListNode) node.operand).elements.size() < 2) bc.throwCompilerException("atan2 requires two arguments");
        ListNode list = (ListNode) node.operand;
        list.elements.get(0).accept(bc); int rs1 = bc.lastResultReg;
        list.elements.get(1).accept(bc); int rs2 = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emitWithToken(Opcodes.ATAN2, node.getIndex()); bc.emitReg(rd); bc.emitReg(rs1); bc.emitReg(rs2);
        bc.lastResultReg = rd;
    }

    private static void visitEach(BytecodeCompiler bc, OperatorNode node) {
        if (node.operand == null) bc.throwCompilerException("each requires an argument");
        rejectKeyValueHashSliceAggregate(bc, node, "each");
        markHashDereferenceForRead(node.operand);
        bc.compileNode(node.operand, -1, RuntimeContextType.LIST);
        int containerReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emitWithToken(Opcodes.EACH, node.getIndex()); bc.emitReg(rd); bc.emitReg(containerReg); bc.emit(bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void rejectKeyValueHashSliceAggregate(BytecodeCompiler bc, OperatorNode node, String operator) {
        if (BytecodeCompiler.isKeyValueHashSlice(node.operand)) {
            bc.throwCompilerException("Experimental " + operator + " on scalar is now forbidden");
        }
    }

    private static void markHashDereferenceForRead(Node operand) {
        if (operand instanceof OperatorNode hashDeref && hashDeref.operator.equals("%")) {
            hashDeref.setAnnotation("autovivificationHashSliceSource", true);
            hashDeref.setAnnotation("autovivificationHashSliceStore", false);
            hashDeref.setAnnotation("autovivificationHashSliceUndefinedRead", true);
        }
    }

    private static void visitGlob(BytecodeCompiler bc, OperatorNode node) {
        int globId = ScalarGlobOperator.allocateId();
        bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
        int patternReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.GLOB_OP); bc.emitReg(rd); bc.emit(globId); bc.emitReg(patternReg); bc.emit(bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitDoFile(BytecodeCompiler bc, OperatorNode node) {
        bc.compileNode(node.operand, -1, RuntimeContextType.SCALAR);
        int fileReg = bc.lastResultReg;
        int rd = bc.allocateOutputRegister();
        bc.emit(Opcodes.DO_FILE); bc.emitReg(rd); bc.emitReg(fileReg); bc.emit(bc.currentCallContext);
        bc.lastResultReg = rd;
    }

    private static void visitGoto(BytecodeCompiler bc, OperatorNode node) {
        String labelStr = null;
        if (node.operand instanceof ListNode labelNode && !labelNode.elements.isEmpty()) {
            Node arg = labelNode.elements.getFirst();

            // In statement position the parser represents bare __SUB__ as an
            // identifier. Normalize it to the operator form consumed by the
            // tail-call path below instead of treating it as a goto label.
            if (arg instanceof IdentifierNode identifier && identifier.name.equals("__SUB__")) {
                arg = new OperatorNode("__SUB__", null, identifier.tokenIndex);
            }

            // Static gotos within a defer closure are legal. Computed labels
            // and tail calls can escape that closure and remain prohibited.
            if (bc.isInDeferBlock() && !(arg instanceof IdentifierNode)) {
                bc.throwCleanCompilerException("Can't \"goto\" out of a \"defer\" block", node.getIndex());
            }
            
            // Check if this is goto &NAME or goto &{expr} - a subroutine call form
            // The parser produces: BinaryOperatorNode "(" with left=OperatorNode "&" (for &NAME)
            // or left=BlockNode (for &{expr}) and right=args
            if (arg instanceof BinaryOperatorNode callNode && callNode.operator.equals("(")) {
                Node callTarget = callNode.left;

                // Determine eval scope for runtime check (Perl checks undefined sub before eval context)
                String evalScope = bc.getEvalScopeType();
                // Encode eval scope as string pool index (-1 = not in eval)
                int evalScopeIdx = -1;
                if (evalScope != null && (callTarget instanceof OperatorNode opNode2 && opNode2.operator.equals("&")
                        || callTarget instanceof BlockNode
                        || callTarget instanceof OperatorNode opNode3 && opNode3.operator.equals("$"))) {
                    evalScopeIdx = bc.addToStringPool(evalScope);
                }

                if (callTarget instanceof OperatorNode opNode && opNode.operator.equals("&")) {
                    // This is goto &sub - create a TAILCALL marker and return it
                    int outerContext = bc.currentCallContext;
                    Node codeReference = opNode.operand instanceof IdentifierNode
                            && opNode.getAnnotation("parseTimeCodeRef") != null
                            ? new OperatorNode("\\", opNode, opNode.tokenIndex) : callTarget;
                    bc.compileNode(codeReference, -1, RuntimeContextType.SCALAR);
                    int codeRefReg = bc.lastResultReg;
                    int argsReg;
                    boolean currentArgs = isAtUnderscore(callNode.right);
                    if (currentArgs) {
                        argsReg = -1;
                    } else {
                        bc.compileNode(callNode.right, -1, RuntimeContextType.LIST);
                        argsReg = bc.lastResultReg;
                    }
                    String namedTarget = opNode.operand instanceof IdentifierNode id
                            ? NameNormalizer.normalizeVariableName(id.name, bc.getCurrentPackage()) : null;
                    int rd = bc.allocateOutputRegister();
                    bc.emit(Opcodes.GOTO_TAILCALL);
                    bc.emitReg(rd);
                    bc.emitReg(codeRefReg);
                    bc.emitReg(argsReg);
                    bc.emit(outerContext);
                    bc.emit(evalScopeIdx);
                    bc.emit(namedTarget == null ? -1 : bc.addToStringPool(namedTarget));
                    emitSubroutineExitCleanup(bc, rd);
                    bc.emitWithToken(Opcodes.RETURN, node.getIndex());
                    bc.emitReg(rd);
                    bc.lastResultReg = -1;
                    return;
                }
                // Handle goto &{expr} - symbolic code dereference
                // BlockNode contains an expression that evaluates to a subroutine name
                if (callTarget instanceof BlockNode blockNode) {
                    int outerContext = bc.currentCallContext;
                    // Evaluate the block to get the subroutine name/reference
                    bc.compileNode(blockNode, -1, RuntimeContextType.SCALAR);
                    int nameReg = bc.lastResultReg;
                    // Look up the CODE reference using codeDerefNonStrict
                    int codeRefReg = bc.allocateOutputRegister();
                    int pkgIdx = bc.addToStringPool(bc.getCurrentPackage());
                    bc.emit(Opcodes.CODE_DEREF_NONSTRICT);
                    bc.emitReg(codeRefReg);
                    bc.emitReg(nameReg);
                    bc.emit(pkgIdx);
                    // Compile the args
                    bc.compileNode(callNode.right, -1, RuntimeContextType.LIST);
                    int argsReg = bc.lastResultReg;
                    int rd = bc.allocateOutputRegister();
                    bc.emit(Opcodes.GOTO_TAILCALL);
                    bc.emitReg(rd);
                    bc.emitReg(codeRefReg);
                    bc.emitReg(argsReg);
                    bc.emit(outerContext);
                    bc.emit(evalScopeIdx);
                    bc.emit(-1);
                    emitSubroutineExitCleanup(bc, rd);
                    bc.emitWithToken(Opcodes.RETURN, node.getIndex());
                    bc.emitReg(rd);
                    bc.lastResultReg = -1;
                    return;
                }
                // Handle goto &$sub - variable code dereference
                // The parser transforms &$sub into $sub(@_), so callTarget is OperatorNode("$", ...)
                if (callTarget instanceof OperatorNode opNode && opNode.operator.equals("$")) {
                    int outerContext = bc.currentCallContext;
                    // Evaluate the $sub variable to get the CODE reference
                    bc.compileNode(callTarget, -1, RuntimeContextType.SCALAR);
                    int codeRefReg = bc.lastResultReg;
                    // Compile the args
                    bc.compileNode(callNode.right, -1, RuntimeContextType.LIST);
                    int argsReg = bc.lastResultReg;
                    int rd = bc.allocateOutputRegister();
                    bc.emit(Opcodes.GOTO_TAILCALL);
                    bc.emitReg(rd);
                    bc.emitReg(codeRefReg);
                    bc.emitReg(argsReg);
                    bc.emit(outerContext);
                    bc.emit(evalScopeIdx);
                    bc.emit(-1);
                    emitSubroutineExitCleanup(bc, rd);
                    bc.emitWithToken(Opcodes.RETURN, node.getIndex());
                    bc.emitReg(rd);
                    bc.lastResultReg = -1;
                    return;
                }
            }

            // `goto sub { ... }` tail-calls an anonymous coderef with the
            // current argument array.  Do not route it through GOTO_DYNAMIC:
            // a coderef is a tail-call target here, not a computed label.
            if (arg instanceof SubroutineNode) {
                int outerContext = bc.currentCallContext;
                bc.compileNode(arg, -1, RuntimeContextType.SCALAR);
                int codeRefReg = bc.lastResultReg;
                String evalScope = bc.getEvalScopeType();
                int evalScopeIdx = evalScope == null ? -1 : bc.addToStringPool(evalScope);
                int rd = bc.allocateOutputRegister();
                bc.emit(Opcodes.GOTO_TAILCALL);
                bc.emitReg(rd);
                bc.emitReg(codeRefReg);
                // A negative argument register preserves the current @_ array.
                bc.emitReg(-1);
                bc.emit(outerContext);
                bc.emit(evalScopeIdx);
                bc.emit(-1);
                emitSubroutineExitCleanup(bc, rd);
                bc.emitWithToken(Opcodes.RETURN, node.getIndex());
                bc.emitReg(rd);
                bc.lastResultReg = -1;
                return;
            }
            
            if (arg instanceof IdentifierNode) labelStr = ((IdentifierNode) arg).name;
            else {
                // Dynamic goto (goto EXPR) - evaluate expression at runtime
                // Check if EXPR could be a CODE reference (goto &sub handled above)
                bc.compileNode(arg, -1, RuntimeContextType.SCALAR);
                int exprReg = bc.lastResultReg;
                bc.emitWithToken(Opcodes.GOTO_DYNAMIC, node.getIndex());
                bc.emit(exprReg);
                String evalScope = bc.getEvalScopeType();
                bc.emit(evalScope == null ? -1 : bc.addToStringPool(evalScope));
                bc.lastResultReg = -1;
                return;
            }
        }
        if (labelStr == null) {
            // Bare `goto` without args: emit GOTO_DYNAMIC with empty string → runtime error
            int rd = bc.allocateOutputRegister();
            int emptyIdx = bc.addToStringPool("");
            bc.emit(Opcodes.LOAD_STRING);
            bc.emitReg(rd);
            bc.emit(emptyIdx);
            bc.emitWithToken(Opcodes.GOTO_DYNAMIC, node.getIndex());
            bc.emit(rd);
            bc.emit(-1);
            bc.lastResultReg = -1;
            return;
        }
        String evalScope = bc.getEvalScopeType();
        if (bc.isCompilingLoopCondition() || node.getBooleanAnnotation("gotoInLoopCondition")) {
            labelStr = "\u0000invalid-goto-into-construct:" + labelStr;
        }
        BytecodeCompiler.GotoLabelTarget staticTarget =
                labelStr.startsWith("\u0000invalid-goto-into-construct:")
                        ? null : bc.resolveStaticGotoTarget(labelStr, node.getIndex());
        if (bc.isInDeferBlock() && staticTarget == null) {
            bc.throwCleanCompilerException("Can't \"goto\" out of a \"defer\" block", node.getIndex());
        }
        boolean sourceFollowsTargetBlockStart = staticTarget != null
                && staticTarget.owner != null
                && staticTarget.owner.getIndex() <= node.getIndex();
        java.util.Set<Integer> sourceConditionalContexts = bc.gotoConditionalContextsByToken
                .getOrDefault(node.getIndex(), java.util.Set.of());
        boolean sourceAndTargetShareConditional = staticTarget != null
                && staticTarget.simpleConditionalBranch
                && staticTarget.conditionalContexts.stream().anyMatch(sourceConditionalContexts::contains);
        if (staticTarget != null && staticTarget.constructEntry
                && !bc.isInsideGotoLabelBlock(staticTarget.owner)
                && !staticTarget.fieldInitializer
                && !sourceAndTargetShareConditional
                && !sourceFollowsTargetBlockStart) {
            labelStr = "\u0000invalid-goto-into-construct:" + labelStr;
            staticTarget = null;
        }
        if (staticTarget != null && staticTarget.loopBody && !bc.isInsideForeach()) {
            // Preserve the foreach-specific runtime diagnostic rather than
            // emitting a raw PC jump into an uninitialized iterator body.
            // The runtime marker also carries the destination token so the
            // diagnostic points at the label, like the JVM backend does.
            labelStr = "\u0000invalid-goto-into-foreach:" + staticTarget.tokenIndex;
            staticTarget = null;
        }
        if (staticTarget != null && staticTarget.owner != null
                && staticTarget.owner.getBooleanAnnotation("givenBlock")
                && !node.getBooleanAnnotation("insideGivenBlock")) {
            // A raw PC jump into `given` skips its topicalizer and control
            // block setup.  Static gotos normally bypass GOTO_DYNAMIC, so
            // reject this at the resolved target just as the dynamic path
            // does at runtime.
            bc.throwCompilerException("Can't \"goto\" into a \"given\" block", node.getIndex());
        }
        if (staticTarget != null) {
            if (bc.emitTryFinallyGoto(labelStr, staticTarget, evalScope, node.getIndex())) {
                bc.lastResultReg = -1;
                return;
            }
            // Static gotos bind to the nearest containing block, never to the
            // final entry of the name-only dynamic map.
            bc.emit(Opcodes.GOTO);
            int patchPc = bc.bytecodeSize;
            bc.emitInt(0);
            if (staticTarget.pc != null) {
                bc.patchIntOffset(patchPc, staticTarget.pc);
            } else {
                // The label may lie past lexical declarations that this
                // jump skips; record the source's scope chain so the label
                // can reset exactly those registers.
                bc.pendingGotos.add(new Object[] { patchPc, staticTarget,
                        bc.symbolTable.getAllScopedEntries() });
            }
            bc.lastResultReg = -1;
            return;
        }
        if (bc.isSmartmatchPredicate) {
            bc.throwCleanCompilerException("Can't find label " + labelStr, node.getIndex());
        }
        if (bc.emitTryFinallyGoto(labelStr, null, evalScope, node.getIndex())) {
            bc.lastResultReg = -1;
            return;
        }
        // Always use the resolver instead of emitting a raw PC jump.  A PC is
        // only valid after all enclosing construct prologues have run; raw
        // jumps previously let an eval enter a foreach body with a temporary
        // string in its iterator register.  The resolver preserves ordinary
        // intra-frame gotos while enforcing that boundary.
        int rd = bc.allocateOutputRegister();
        int labelIdx = bc.addToStringPool(labelStr);
        bc.emit(Opcodes.LOAD_STRING);
        bc.emitReg(rd);
        bc.emit(labelIdx);
        bc.emitWithToken(Opcodes.GOTO_DYNAMIC, node.getIndex());
        bc.emit(rd);
        bc.emit(evalScope == null ? -1 : bc.addToStringPool(evalScope));
        bc.lastResultReg = -1;
    }
}
