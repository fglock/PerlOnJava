package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.backend.bytecode.VariableCollectorVisitor;
import org.perlonjava.backend.jvm.astrefactor.BlockRefactor;
import org.perlonjava.frontend.analysis.BytecodeSizeEstimator;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.BooleanCallContext;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.ControlFlowType;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.GlobalContext;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeBase;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeControlFlowList;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_REFS;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_SUBS;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_VARS;

/**
 * The EmitSubroutine class is responsible for handling subroutine-related operations
 * and generating the corresponding bytecode using ASM.
 */
public class EmitSubroutine {
    // Feature flags for control flow implementation
    // 
    // IMPORTANT:
    // These flags are intentionally conservative and are part of perl5 test-suite stability.
    // In particular, many core tests rely on SKIP/TODO blocks implemented via test.pl:
    //   sub skip { ...; last SKIP; }
    // which requires non-local control flow (LAST/NEXT/REDO/GOTO) to propagate across
    // subroutine boundaries correctly.
    //
    // Historically, toggling these flags has caused large test regressions (e.g. op/pack.t collapsing)
    // and JVM verifier/ASM frame computation failures due to stack-map frame merge issues.
    // Do not change these settings unless you also re-run the perl5 test suite and verify
    // both semantics and bytecode verification.
    // 
    // WHAT THIS WOULD DO IF ENABLED:
    // After every subroutine call, check if the returned RuntimeList is a RuntimeControlFlowList
    // (marked with last/next/redo/goto), and if so, immediately propagate it to returnLabel
    // instead of continuing execution. This would enable loop handlers to catch control flow
    // at the loop level instead of propagating all the way up the call stack.
    //
    // WHY IT'S DISABLED:
    // The inline check pattern causes ArrayIndexOutOfBoundsException in ASM's frame computation:
    //   DUP                                    // Duplicate result
    //   INSTANCEOF RuntimeControlFlowList      // Check if marked
    //   IFEQ notMarked                        // Branch
    //   ASTORE tempSlot                       // Store (slot allocated dynamically)
    //   emitPopInstructions(0)                // Clean stack
    //   ALOAD tempSlot                        // Restore
    //   GOTO returnLabel                      // Propagate
    //   notMarked: POP                        // Discard duplicate
    //
    // The complex branching with dynamic slot allocation breaks ASM's ability to merge frames
    // at the branch target, especially when the tempSlot is allocated after the branch instruction.
    //
    // INVESTIGATION NEEDED:
    // 1. Try allocating tempSlot statically at method entry (not dynamically per call)
    // 2. Try simpler pattern without DUP (accept performance hit of extra ALOAD/ASTORE)
    // 3. Try manual frame hints with visitFrame() at merge points
    // 4. Consider moving check to VOID context only (after POP) - but this loses marked returns
    // 5. Profile real-world code to see if this optimization actually matters
    //
    // CURRENT WORKAROUND:
    // Without call-site checks, marked returns propagate through normal return paths.
    // This works correctly but is less efficient for deeply nested loops crossing subroutines.
    // Performance impact is minimal since most control flow is local (uses plain JVM GOTO).
    private static final boolean ENABLE_CONTROL_FLOW_CHECKS = true;

    // Set to true to enable debug output for control flow checks
    private static final boolean DEBUG_CONTROL_FLOW = false;

    /**
     * Emits bytecode for a subroutine, including handling of closure variables.
     *
     * @param ctx  The context used for code emission.
     * @param node The subroutine node representing the subroutine.
     */
    public static void emitSubroutine(EmitterContext ctx, SubroutineNode node) {
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("SUB start");
        if (node.getBooleanAnnotation("futureAsyncAwaitSub")
                && !org.perlonjava.frontend.parser.FutureAsyncAwaitParser.hasAwaitableFuture(node)) {
            throw new PerlCompilerException(
                    node.tokenIndex,
                    org.perlonjava.frontend.parser.FutureAsyncAwaitParser.BACKEND_MESSAGE,
                    ctx.errorUtil);
        }
        if (ctx.contextType == RuntimeContextType.VOID) {
            return;
        }
        // This generated body will instantiate a nested CODE object at runtime.
        // Its invocation frame owns capture cleanup until the object is stored,
        // returned, or discarded.
        if (ctx.javaClassInfo != null) {
            ctx.javaClassInfo.jvmClosureFrameRequired = true;
        }
        MethodVisitor mv = ctx.mv;

        Set<String> declaredLexicalNames = new LinkedHashSet<>();
        boolean tracksRuntimeRegexLexicals = false;
        boolean hasEvalString = false;
        boolean hasStateVariableDeclarations = false;
        if (node.block != null) {
            VariableCollectorVisitor metadataCollector = new VariableCollectorVisitor(
                    new HashSet<>(), declaredLexicalNames);
            node.block.accept(metadataCollector);
            tracksRuntimeRegexLexicals = metadataCollector.requiresAllRuntimeLexicals();
            hasEvalString = metadataCollector.hasEvalString();
            hasStateVariableDeclarations = metadataCollector.hasStateVariableDeclarations();
        }

        // Retrieve closure variable list (copy to avoid corrupting the cache)
        Map<Integer, SymbolTable.SymbolEntry> visibleVariables = new TreeMap<>(ctx.symbolTable.getAllVisibleVariables());

        // IMPORTANT: Package-level subs (named subs) should NOT capture closure variables from their 
        // definition context. Only anonymous subs (my sub, state sub, or true anonymous subs) should
        // capture variables. This prevents issues like defining 'sub bar::foo' inside a block with
        // 'our sub foo' from incorrectly capturing the 'our sub' as a closure variable.
        // Note: "(eval)" is a special name for eval blocks which should capture variables like anonymous subs
        boolean isPackageSub = node.name != null && !node.name.equals("<anon>") && !node.name.equals("(eval)");
        if (isPackageSub) {
            // Package subs should not capture any closure variables
            // They can only access global variables and their parameters
            visibleVariables.clear();
        } else {
            // For anonymous/lexical subs, filter out 'our sub' declarations only
            visibleVariables.entrySet().removeIf(entry -> {
                SymbolTable.SymbolEntry symbolEntry = entry.getValue();
                if (symbolEntry.name().startsWith("&") && symbolEntry.ast() instanceof OperatorNode operatorNode) {
                    Boolean isOurSub = (Boolean) operatorNode.getAnnotation("isOurSub");
                    return isOurSub != null && isOurSub;
                }
                return false;
            });
        }

        // Optimization: Only capture variables actually used in the subroutine body.
        // This prevents hitting JVM's 255 constructor argument limit for closures
        // in modules like Perl::Tidy that have 200+ lexicals in scope.
        if (!isPackageSub && node.block != null && !visibleVariables.isEmpty()) {
            Set<String> usedVars = new HashSet<>();
            VariableCollectorVisitor collector = new VariableCollectorVisitor(usedVars);
            node.block.accept(collector);
            if (!collector.requiresAllRuntimeLexicals()) {
                int skip = EmitterMethodCreator.skipVariables;
                int pos = 0;
                Iterator<Map.Entry<Integer, SymbolTable.SymbolEntry>> it =
                        visibleVariables.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<Integer, SymbolTable.SymbolEntry> entry = it.next();
                    if (pos >= skip && !usedVars.contains(entry.getValue().name())) {
                        it.remove();
                    }
                    pos++;
                }
            }
        }

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("AnonSub ctx.symbolTable.getAllVisibleVariables");

        Set<String> directLeafCaptures = new HashSet<>();
        for (SymbolTable.SymbolEntry entry : visibleVariables.values()) {
            directLeafCaptures.add(entry.name());
        }
        ArrayList<String> directLeafCaptureNames = new ArrayList<>();
        boolean directLeafIntegerAddition = !isPackageSub
                && !tracksRuntimeRegexLexicals
                && isDirectLeafIntegerAddition(node.block, directLeafCaptures,
                        directLeafCaptureNames);

        // Create a new symbol table for the subroutine, but manually add only the filtered variables
        ScopedSymbolTable newSymbolTable = new ScopedSymbolTable();
        newSymbolTable.enterScope();
        Map<Integer, Integer> sourceLexicalSlotMap = new HashMap<>();

        // Add only the filtered visible variables (excluding 'our sub' entries)
        // IMPORTANT: Use the 4-argument version to preserve the original perlPackage
        // This is critical for 'our' variables declared in BEGIN captures (PerlOnJava::_BEGIN_*)
        // which must retain their original package to work correctly with the 'local' fix
        for (Map.Entry<Integer, SymbolTable.SymbolEntry> visibleEntry : visibleVariables.entrySet()) {
            SymbolTable.SymbolEntry entry = visibleEntry.getValue();
            int localIndex = newSymbolTable.addVariable(
                    entry.name(), entry.decl(), entry.perlPackage(), entry.ast());
            sourceLexicalSlotMap.put(visibleEntry.getKey(), localIndex);
        }

        // Copy package, subroutine, and flags from the current context
        newSymbolTable.setCurrentPackage(ctx.symbolTable.getCurrentPackage(), ctx.symbolTable.currentPackageIsClass());
        // For eval blocks "(eval)", set the subroutine name so caller() reports it correctly
        if ("(eval)".equals(node.name)) {
            newSymbolTable.setCurrentSubroutine("(eval)");
        } else if (node.name == null || node.name.equals("<anon>")) {
            // True anonymous sub: caller() should report it as "Package::__ANON__",
            // NOT as the enclosing named sub. Matches Perl 5 behavior.
            newSymbolTable.setCurrentSubroutine(ctx.symbolTable.getCurrentPackage() + "::__ANON__");
        } else {
            newSymbolTable.setCurrentSubroutine(ctx.symbolTable.getCurrentSubroutine());
        }
        java.util.BitSet definitionWarningFlags =
                node.block.getAnnotation("definitionWarningFlags") instanceof java.util.BitSet bits
                        ? (java.util.BitSet) bits.clone()
                        : (java.util.BitSet) ctx.symbolTable.warningFlagsStack.peek().clone();
        java.util.BitSet definitionWarningFatalFlags =
                node.block.getAnnotation("definitionWarningFatalFlags") instanceof java.util.BitSet bits
                        ? (java.util.BitSet) bits.clone()
                        : (java.util.BitSet) ctx.symbolTable.warningFatalStack.peek().clone();
        java.util.BitSet definitionWarningDisabledFlags =
                node.block.getAnnotation("definitionWarningDisabledFlags") instanceof java.util.BitSet bits
                        ? (java.util.BitSet) bits.clone()
                        : (java.util.BitSet) ctx.symbolTable.warningDisabledStack.peek().clone();
        int definitionFeatureFlags =
                node.block.getAnnotation("definitionFeatureFlags") instanceof Integer value
                        ? value
                        : ctx.symbolTable.featureFlagsStack.peek();
        int definitionLexicalHints =
                node.block.getAnnotation("definitionStrictOptions") instanceof Integer value
                        ? value
                        : ctx.symbolTable.strictOptionsStack.peek();

        newSymbolTable.invalidateWarningBitsCache();
        newSymbolTable.warningFlagsStack.pop();
        newSymbolTable.warningFlagsStack.push(definitionWarningFlags);
        newSymbolTable.warningFatalStack.pop();
        newSymbolTable.warningFatalStack.push(definitionWarningFatalFlags);
        newSymbolTable.warningDisabledStack.pop();
        newSymbolTable.warningDisabledStack.push(definitionWarningDisabledFlags);
        newSymbolTable.featureFlagsStack.pop();
        newSymbolTable.featureFlagsStack.push(definitionFeatureFlags);
        newSymbolTable.strictOptionsStack.pop();
        newSymbolTable.strictOptionsStack.push(definitionLexicalHints);

        String[] newEnv = newSymbolTable.getVariableNames();
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("AnonSub " + newSymbolTable);

        // Reset the index counter to start after the closure variables
        // This prevents allocateLocalVariable() from creating slots that overlap with uninitialized slots
        // We need to use the MAXIMUM of newEnv.length and the current index to avoid conflicts
        int currentVarIndex = newSymbolTable.getCurrentLocalVariableIndex();
        int resetTo = Math.max(newEnv.length, currentVarIndex);
        newSymbolTable.resetLocalVariableIndex(resetTo);

        // Create the new method context
        JavaClassInfo newJavaClassInfo = new JavaClassInfo();
        newJavaClassInfo.isSubroutineBody = !node.useTryCatch
                || node.name != null && !node.name.equals("(eval)");
        newJavaClassInfo.isTryExpressionWrapper =
                node.getBooleanAnnotation("tryExpressionWrapper");
        newJavaClassInfo.isSmartmatchPredicate = node.getBooleanAnnotation("smartmatchPredicate");
        newJavaClassInfo.isSortComparator = node.getBooleanAnnotation("isSortComparator");
        // Eval blocks are compiled as separate methods, but a goto inside one
        // still observes labels structurally contained by the enclosing method.
        // Carry the loop-body set so it can reject an illegal entry before the
        // loop's iterator/control state has been initialized.
        if (ctx.javaClassInfo != null) {
            if (node.useTryCatch && ctx.javaClassInfo.gotoLabelsInsideLoop != null
                    && !ctx.javaClassInfo.gotoLabelsInsideLoop.isEmpty()) {
                newJavaClassInfo.ensureGotoCollections();
                newJavaClassInfo.gotoLabelsInsideLoop.addAll(ctx.javaClassInfo.gotoLabelsInsideLoop);
            }
            if (ctx.javaClassInfo.gotoLabelsInsideDefer != null
                    && !ctx.javaClassInfo.gotoLabelsInsideDefer.isEmpty()) {
                newJavaClassInfo.ensureGotoCollections();
                newJavaClassInfo.gotoLabelsInsideDefer.addAll(ctx.javaClassInfo.gotoLabelsInsideDefer);
            }
        }
        // A subroutine body is emitted into a separate JavaClassInfo from the
        // containing file/block. Collect its defer destinations here so a
        // goto compiled before the defer registration can still diagnose an
        // attempted entry rather than degrading to a missing-label error.
        newJavaClassInfo.ensureGotoCollections();
        EmitBlock.collectDeferLabels(node.block, newJavaClassInfo.gotoLabelsInsideDefer);
        if (node.useTryCatch) {
            // The eval body is compiled into a fresh method before its own
            // visitor has emitted control flow.  Establish its protected
            // foreach destinations now, rather than relying on labels from
            // the parent method's later traversal.
            EmitBlock.collectEvalLoopBodyLabels(node.block, newJavaClassInfo);
        }
        
        // Check if this subroutine is a defer block - control flow restrictions apply
        Boolean isDeferBlock = (Boolean) node.getAnnotation("isDeferBlock");
        if (isDeferBlock != null && isDeferBlock) {
            newJavaClassInfo.isInDeferBlock = true;
        }

        // Check if this is an eval block - goto &sub is prohibited
        if (node.useTryCatch) {
            newJavaClassInfo.isInEvalBlock = true;
        }

        java.util.Set<Integer> capturedVariableIndices = new java.util.HashSet<>();
        for (SymbolTable.SymbolEntry entry : visibleVariables.values()) {
            int capturedIndex = newSymbolTable.getVariableIndex(entry.name());
            if (capturedIndex >= EmitterMethodCreator.skipVariables) {
                capturedVariableIndices.add(capturedIndex);
            }
        }
        newJavaClassInfo.capturedVariableIndices = capturedVariableIndices;

        // Check if this subroutine is a map/grep block - return should propagate non-locally
        Boolean isMapGrepBlock = (Boolean) node.getAnnotation("isMapGrepBlock");
        if (isMapGrepBlock != null && isMapGrepBlock) {
            newJavaClassInfo.isMapGrepBlock = true;
        }
        
        EmitterContext subCtx =
                new EmitterContext(
                        newJavaClassInfo, // Internal Java class name
                        newSymbolTable, // Closure symbolTable
                        null, // Method visitor
                        null, // Class writer
                        RuntimeContextType.RUNTIME, // Call context
                        true, // Is boxed
                        ctx.errorUtil, // Error message utility
                        ctx.compilerOptions,
                        null);
        subCtx.sourceLexicalSlotMap = sourceLexicalSlotMap;
        subCtx.isAnonymousSubroutine = (node.name == null || node.name.equals("<anon>"))
                && !node.useTryCatch && !isSpecialBlockSub(node);
        
        int skipVariables = EmitterMethodCreator.skipVariables; // Skip (this, @_, wantarray)
        
        try {
            if (node.getBooleanAnnotation("futureAsyncAwaitSub")) {
                InterpretedCode interpreted = EmitterMethodCreator.compileToInterpreter(
                        node.block, subCtx, node.useTryCatch);
                interpreted.futureAsyncAwaitSub = true;
                interpreted.futureAsyncAwaitFutureClass =
                        (String) node.getAnnotation("futureAsyncAwaitFutureClass");
                throw new InterpreterFallbackException(interpreted, newEnv);
            }
            // Existing MethodTooLarge handling falls back to the interpreter,
            // but it only runs after ASM has built the whole method. Large
            // generated aggregate literals can exhaust memory in frame
            // computation before ASM reports that limit. Estimate the body
            // first and send oversized subroutines through the same fallback.
            if (node.block != null
                    && BytecodeSizeEstimator.estimateSnippetSize(node.block)
                            > BlockRefactor.LARGE_BYTECODE_SIZE) {
                if (System.getenv("JPERL_SHOW_FALLBACK") != null) {
                    System.err.println(
                            "Note: Estimated subroutine too large, using interpreter backend.");
                }
                InterpretedCode interpreted = EmitterMethodCreator.compileToInterpreter(
                        node.block, subCtx, node.useTryCatch);
                throw new InterpreterFallbackException(interpreted, newEnv);
            }
            Class<?> generatedClass =
                    EmitterMethodCreator.createClassWithMethod(
                            subCtx, node.block, node.useTryCatch
                    );
            String deparseSourceText = ctx.compilerOptions == null
                    ? null
                    : (ctx.compilerOptions.deparseSourceCode != null
                            ? ctx.compilerOptions.deparseSourceCode
                            : ctx.compilerOptions.code);
            boolean deparseSourceNeedsRegistry = exceedsModifiedUtf8ConstantLimit(deparseSourceText);
            if (deparseSourceNeedsRegistry) {
                RuntimeCode.registerDeparseSourceText(
                        subCtx.javaClassInfo.javaClassName, deparseSourceText);
            }
            try {
                // HotSpot can defer verification of a generated lazy sub until
                // it is first invoked. If that happens after the enclosing file
                // body has made writes, a file-level retry replays those writes.
                // Resolve apply() now so only the invalid sub falls back.
                generatedClass.getDeclaredMethod(
                        "apply", RuntimeArray.class, int.class);
            } catch (VerifyError | ClassFormatError verificationFailure) {
                InterpretedCode interpreted = EmitterMethodCreator.compileToInterpreter(
                        node.block, subCtx, node.useTryCatch);
                throw new InterpreterFallbackException(interpreted, newEnv, verificationFailure);
            } catch (NoSuchMethodException reflectionFailure) {
                throw new PerlCompilerException(
                        "Failed to resolve generated subroutine: "
                                + reflectionFailure.getMessage());
            }
            String newClassNameDot = subCtx.javaClassInfo.javaClassName.replace('/', '.');
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Generated class name: " + newClassNameDot + " internal " + subCtx.javaClassInfo.javaClassName);
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Generated class env:  " + Arrays.toString(newEnv));
            RuntimeCode.registerAnonymousSub(
                    subCtx.javaClassInfo.javaClassName, generatedClass); // Cache the class
            Set<String> packageAliasCaptures = new HashSet<>();
            for (SymbolTable.SymbolEntry entry : visibleVariables.values()) {
                if ("our".equals(entry.decl()) && (entry.perlPackage() == null
                        || !entry.perlPackage().startsWith("PerlOnJava::_BEGIN_"))) {
                    packageAliasCaptures.add(entry.name());
                }
            }
            org.perlonjava.frontend.analysis.CvOptree.registerClass(
                    generatedClass, node.block, ctx.errorUtil, packageAliasCaptures);
            RuntimeCode.registerDisabledWarnings(
                    subCtx.javaClassInfo.javaClassName,
                    newSymbolTable.getDisabledWarningCategories());

            String cvStartFile = "-e";
            int cvStartLine = 0;
            if (ctx.errorUtil != null && node.block != null) {
                var loc = ctx.errorUtil.getSourceLocationAccurate(node.block.getIndex());
                cvStartLine = loc.lineNumber();
                if (loc.fileName() != null && !loc.fileName().isEmpty()) {
                    cvStartFile = loc.fileName();
                }
            } else if (ctx.compilerOptions != null && ctx.compilerOptions.fileName != null) {
                cvStartFile = ctx.compilerOptions.fileName;
            }
            Object callbackSourceLine = node.getAnnotation("regexCallbackSourceLine");
            if (callbackSourceLine instanceof Number number) {
                cvStartLine = number.intValue();
            }
            int deparseSourceOffset = -1;
            int deparseSourceEnd = -1;
            if (ctx.errorUtil != null) {
                // The subroutine node carries the lexer token index.  The
                // block's index is the first AST child index and can point at
                // a later enclosing block for adjacent anonymous subs,
                // causing Storable::Deparse to retain the wrong source.
                deparseSourceOffset = ctx.errorUtil.getSourceOffset(node.getIndex());
                if (node.sourceEndTokenIndex >= 0) {
                    deparseSourceEnd = ctx.errorUtil.getSourceOffset(node.sourceEndTokenIndex);
                }
            }
            int deparseFlags = 0;
            if (node.getBooleanAnnotation("simpleLexicalConstantCandidate")) {
                deparseFlags |= 0x40000000;
            }
            int strictAll = HINT_STRICT_REFS | HINT_STRICT_SUBS | HINT_STRICT_VARS;
            if ((ctx.symbolTable.getStrictOptions() & strictAll) == strictAll) {
                deparseFlags |= RuntimeCode.DEPARSE_FLAG_STRICT;
            }
            if (ctx.symbolTable.warningFlagsStack != null
                    && !ctx.symbolTable.warningFlagsStack.isEmpty()
                    && !ctx.symbolTable.warningFlagsStack.peek().isEmpty()) {
                deparseFlags |= RuntimeCode.DEPARSE_FLAG_WARNINGS;
            }

            // Register this optree's constants and nested anonymous optrees.
            // The parent CV owns nested anonymous constants as the template
            // from which later closure instances are created.
            RuntimeBase[] padConstants = subCtx.javaClassInfo.padConstants == null
                    ? new RuntimeBase[0]
                    : subCtx.javaClassInfo.padConstants.toArray(new RuntimeBase[0]);
            Map<String, RuntimeBase[]> embeddedPadConstants =
                    subCtx.javaClassInfo.embeddedPadConstants;
            Map<String, Set<String>> embeddedPadDescendants =
                    subCtx.javaClassInfo.embeddedPadConstantDescendants;
            if (padConstants.length != 0 || !embeddedPadConstants.isEmpty()) {
                RuntimeCode.registerPadConstants(subCtx.javaClassInfo.javaClassName,
                        padConstants, embeddedPadConstants, embeddedPadDescendants);
                // Eval-block code is still a persistent part of its parent
                // CV's compiled body. The try/catch wrapper changes how the
                // block executes, not who owns its direct-call sites and pad
                // constants across repeated executions.
                boolean embeddedAnonymousOptree = node.useTryCatch
                            || node.name == null || node.name.equals("<anon>")
                            || node.getBooleanAnnotation("isMapGrepBlock")
                            || node.getBooleanAnnotation("inheritsSelfReference")
                            || node.getBooleanAnnotation("regexCallbackPseudoBlock");
                if (embeddedAnonymousOptree && ctx.javaClassInfo != null) {
                    ctx.javaClassInfo.addEmbeddedPadConstants(
                            subCtx.javaClassInfo.javaClassName,
                            padConstants,
                            embeddedPadConstants,
                            embeddedPadDescendants);
                }
            }

            // Direct instantiation approach - no reflection needed!

            // 1. NEW - Create new instance
            mv.visitTypeInsn(Opcodes.NEW, subCtx.javaClassInfo.javaClassName);
            mv.visitInsn(Opcodes.DUP);

            // 2. Load all captured variables for the constructor
            int newIndex = 0;
            for (Integer currentIndex : visibleVariables.keySet()) {
                if (newIndex >= skipVariables) {
                    mv.visitVarInsn(Opcodes.ALOAD, currentIndex); // Load the captured variable
                }
                newIndex++;
            }

            // 3. Build the constructor descriptor
            StringBuilder constructorDescriptor = new StringBuilder("(");
            for (int i = skipVariables; i < newEnv.length; i++) {
                String descriptor = EmitterMethodCreator.getVariableDescriptor(newEnv[i]);
                constructorDescriptor.append(descriptor);
            }
            constructorDescriptor.append(")V");

            // 4. INVOKESPECIAL - Call the constructor
            mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    subCtx.javaClassInfo.javaClassName,
                    "<init>",
                    constructorDescriptor.toString(),
                    false);

            // 5. Create a CODE variable using RuntimeCode.makeCodeObject
            // Always pass the current package name (CvSTASH) so anonymous subs
            // know which package they were compiled in. This is critical for
            // $AUTOLOAD being set in the correct package and for B::svref_2object->STASH->NAME.
            if (node.prototype != null) {
                mv.visitLdcInsn(node.prototype);
            } else {
                mv.visitInsn(Opcodes.ACONST_NULL);
            }
            String callbackPackage = node.getAnnotation("regexCallbackPackage") instanceof String pkg
                    ? pkg : ctx.symbolTable.getCurrentPackage();
            mv.visitLdcInsn(callbackPackage);
            mv.visitLdcInsn(cvStartFile);
            mv.visitLdcInsn(cvStartLine);
            if (deparseSourceNeedsRegistry) {
                mv.visitLdcInsn(subCtx.javaClassInfo.javaClassName);
                mv.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "getDeparseSourceText",
                        "(Ljava/lang/String;)Ljava/lang/String;",
                        false);
            } else if (deparseSourceText != null) {
                mv.visitLdcInsn(deparseSourceText);
            } else {
                mv.visitInsn(Opcodes.ACONST_NULL);
            }
            mv.visitLdcInsn(deparseFlags);
            mv.visitLdcInsn(deparseSourceOffset);
            mv.visitLdcInsn(deparseSourceEnd);
            mv.visitLdcInsn(definitionLexicalHints);
            mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "makeCodeObject",
                    "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;IIII)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            emitFunctionParametersMetadata(mv, node.block);
            int endLocationToken = node.cvEndLocationTokenIndex();
            if (ctx.errorUtil != null && endLocationToken >= 0) {
                var endLocation = ctx.errorUtil.getSourceLocationAccurate(endLocationToken);
                if (endLocation.fileName() != null && endLocation.lineNumber() > 0) {
                    mv.visitLdcInsn(endLocation.fileName());
                    mv.visitLdcInsn(endLocation.lineNumber());
                    mv.visitMethodInsn(
                            Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "setCvEndLocation",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                }
            }
            mv.visitInsn(subCtx.javaClassInfo.jvmClosureFrameRequired
                    ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "setJvmClosureFrameRequired",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Z)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            mv.visitInsn(subCtx.javaClassInfo.pristineArgsSnapshotRequired
                    ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "setPristineArgsSnapshotRequired",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Z)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            if (node.getBooleanAnnotation("simpleLexicalConstantCandidate")
                    || node.getBooleanAnnotation("lexicalLiteralConstantCv")) {
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "setConstantCv",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
            if (node.getAnnotation("deferredConstantCvError") instanceof String error) {
                mv.visitLdcInsn(error);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "throwDeferredConstantCvError",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
            if (node.getBooleanAnnotation("generatedClassConstructor")
                    || (node.block instanceof AbstractNode blockNode
                    && blockNode.getBooleanAnnotation("generatedClassConstructor"))) {
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "markGeneratedClassConstructor",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
            if (node.getBooleanAnnotation("classAdjustBlock")
                    || (node.block instanceof AbstractNode blockNode
                    && blockNode.getBooleanAnnotation("classAdjustBlock"))) {
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "markClassAdjustBlock",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
            if (node.block.getAnnotation("deferredClosureWarning") instanceof String warning) {
                mv.visitLdcInsn(warning);
                mv.visitLdcInsn((String) node.block.getAnnotation("deferredClosureWarningLocation"));
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "emitDeferredClosureWarning",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
        } catch (InterpreterFallbackException fallback) {
            // JVM compilation failed (e.g., ASM frame crash) - use InterpretedCode instead
            if (System.getenv("JPERL_SHOW_FALLBACK") != null && fallback.getCause() != null) {
                System.err.println(EmitterMethodCreator.fallbackDiagnostic(subCtx, node, fallback));
            }
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Using interpreter fallback for subroutine");
            
            // Set CvSTASH on the InterpretedCode if not already set
            if (fallback.interpretedCode.packageName == null) {
                fallback.interpretedCode.packageName =
                        node.getAnnotation("regexCallbackPackage") instanceof String pkg
                                ? pkg : ctx.symbolTable.getCurrentPackage();
            }
            
            // Store the InterpretedCode in the interpretedSubs map with a unique key
            String fallbackKey = "interpreted_" + System.identityHashCode(fallback.interpretedCode);
            RuntimeCode.putInterpretedSub(fallbackKey, fallback.interpretedCode);
            
            // Generate bytecode to retrieve and configure the InterpretedCode
            // 1. Load the InterpretedCode from the map
            mv.visitLdcInsn(fallbackKey);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "getInterpretedSub",
                    "(Ljava/lang/String;)Ljava/lang/Object;",
                    false);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/backend/bytecode/InterpretedCode");
            
            // 2. Build RuntimeBase[] array of captured variables
            int numCaptured = newEnv.length - skipVariables;
            if (numCaptured > 0) {
                // Store the InterpretedCode temporarily
                int codeSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitVarInsn(Opcodes.ASTORE, codeSlot);
                
                // Create array for captured vars
                mv.visitLdcInsn(numCaptured);
                mv.visitTypeInsn(Opcodes.ANEWARRAY, "org/perlonjava/runtime/runtimetypes/RuntimeBase");
                
                // Fill the array with captured variables
                int arrayIndex = 0;
                int varIndex = 0;
                for (Integer currentIndex : visibleVariables.keySet()) {
                    if (varIndex >= skipVariables) {
                        mv.visitInsn(Opcodes.DUP);
                        mv.visitLdcInsn(arrayIndex);
                        mv.visitVarInsn(Opcodes.ALOAD, currentIndex);
                        mv.visitInsn(Opcodes.AASTORE);
                        arrayIndex++;
                    }
                    varIndex++;
                }
                
                // Call withCapturedVars to create a new InterpretedCode with captured vars
                int arraySlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitVarInsn(Opcodes.ASTORE, arraySlot);
                
                mv.visitVarInsn(Opcodes.ALOAD, codeSlot);
                mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/backend/bytecode/InterpretedCode",
                        "withCapturedVars",
                        "([Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/backend/bytecode/InterpretedCode;",
                        false);
                mv.visitInsn(Opcodes.DUP);
                mv.visitVarInsn(Opcodes.ALOAD, arraySlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "recordInterpretedCaptureOwners",
                        "(Lorg/perlonjava/backend/bytecode/InterpretedCode;[Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/backend/bytecode/InterpretedCode;",
                        false);
            }
            
            // 3. Wrap in RuntimeScalar(RuntimeCode)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
            mv.visitInsn(Opcodes.DUP_X1);
            mv.visitInsn(Opcodes.SWAP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "<init>",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeCode;)V",
                    false);
            
            // Set prototype if needed
            if (node.prototype != null) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitFieldInsn(Opcodes.GETFIELD,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "value",
                        "Ljava/lang/Object;");
                mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeCode");
                mv.visitLdcInsn(node.prototype);
                mv.visitFieldInsn(Opcodes.PUTFIELD,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "prototype",
                        "Ljava/lang/String;");
            }
        }

        // The annotation applies to both generated JVM CVs and interpreter
        // fallbacks. Apply it after the backend branch so __SUB__ sees the
        // same lexical display name on either path.
        if (node.getAnnotation("lexicalSubDisplayName") instanceof String lexicalName) {
            mv.visitLdcInsn(lexicalName);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "setLexicalSubDisplayName",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }

        // Set isMapGrepBlock on the RuntimeCode so RuntimeCode.apply() can propagate
        // non-local returns through map/grep blocks
        if (isMapGrepBlock != null && isMapGrepBlock) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "value",
                    "Ljava/lang/Object;");
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeCode");
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitFieldInsn(Opcodes.PUTFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "isMapGrepBlock",
                    "Z");

            // map/grep blocks are callbacks within the current Perl sub, not
            // anonymous Perl subs of their own. Preserve the enclosing __SUB__.
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    ctx.javaClassInfo.javaClassName,
                    "__SUB__",
                    "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "inheritSelfReference",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                    false);
        }
        if (node.getBooleanAnnotation("inheritsSelfReference")
                && !(isMapGrepBlock != null && isMapGrepBlock)) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    ctx.javaClassInfo.javaClassName,
                    "__SUB__",
                    "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "inheritSelfReference",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                    false);
        }
        if (node.getBooleanAnnotation("regexCallbackPseudoBlock")) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "value",
                    "Ljava/lang/Object;");
            mv.visitTypeInsn(Opcodes.CHECKCAST,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode");
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitFieldInsn(Opcodes.PUTFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "isRegexCallbackPseudoBlock",
                    "Z");
        }
        if (node.getBooleanAnnotation("quotedRegexCallback")) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "value", "Ljava/lang/Object;");
            mv.visitTypeInsn(Opcodes.CHECKCAST,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode");
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitFieldInsn(Opcodes.PUTFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "isQuotedRegexCallback", "Z");
        }

        // Set isEvalBlock on the RuntimeCode so RuntimeCode.apply() propagates
        // non-local returns through eval BLOCK boundaries
        if (node.useTryCatch) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "value",
                    "Ljava/lang/Object;");
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeCode");
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitFieldInsn(Opcodes.PUTFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "isEvalBlock",
                    "Z");
        }

        if (node.getBooleanAnnotation("tryExpressionWrapper")) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "value",
                    "Ljava/lang/Object;");
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeCode");
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitFieldInsn(Opcodes.PUTFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "isTryExpressionWrapper",
                    "Z");
        }

        // Set attributes if needed (after try-catch, both paths leave RuntimeScalar on stack)
        if (node.attributes != null && !node.attributes.isEmpty()) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                    "value",
                    "Ljava/lang/Object;");
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeCode");
            // Create a new ArrayList and populate it
            mv.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "java/util/ArrayList",
                    "<init>",
                    "()V",
                    false);
            for (String attr : node.attributes) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn(attr);
                mv.visitMethodInsn(Opcodes.INVOKEINTERFACE,
                        "java/util/List",
                        "add",
                        "(Ljava/lang/Object;)Z",
                        true);
                mv.visitInsn(Opcodes.POP); // pop boolean return of add()
            }
            mv.visitFieldInsn(Opcodes.PUTFIELD,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "attributes",
                    "Ljava/util/List;");
        }

        if (node.getAnnotation("functionParametersRuntimeName") instanceof String runtimeName) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(runtimeName);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "configureFunctionParametersRuntime",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;)"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            mv.visitInsn(Opcodes.POP);
        }

        RuntimeScalar compileTimeAttributeCodeRef =
                node.getAnnotation("compileTimeAttributeCodeRef") instanceof RuntimeScalar ref
                        ? ref : null;
        if (compileTimeAttributeCodeRef != null) {
            String key = "compile_time_attr_"
                    + System.identityHashCode(compileTimeAttributeCodeRef);
            RuntimeCode.putInterpretedSub(key, compileTimeAttributeCodeRef);

            // Stack: [compiledRef]
            mv.visitLdcInsn(key);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "getInterpretedSub",
                    "(Ljava/lang/String;)Ljava/lang/Object;",
                    false);
            mv.visitTypeInsn(Opcodes.CHECKCAST,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
            // Stack: [compiledRef, compileTimeRef]
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/perlmodule/Attributes",
                    "adoptCompileTimeCodeRef",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else if (node.name == null && node.attributes != null && !node.attributes.isEmpty()) {
            // Legacy fallback for ASTs created outside the parser.
            java.util.Set<String> builtinAttrs = java.util.Set.of("lvalue", "method", "const");
            boolean hasNonBuiltin = false;
            for (String attr : node.attributes) {
                String name = attr.startsWith("-") ? attr.substring(1) : attr;
                int parenIdx = name.indexOf('(');
                String baseName = parenIdx >= 0 ? name.substring(0, parenIdx) : name;
                if (!builtinAttrs.contains(baseName) && !baseName.equals("prototype")) {
                    hasNonBuiltin = true;
                    break;
                }
            }
            boolean hasConstAttribute = node.attributes.contains("const");
            if (hasNonBuiltin || hasConstAttribute) {
                // Determine if this sub is a closure (captures outer lexical variables).
                // Closures get closure prototype semantics: MODIFY_CODE_ATTRIBUTES receives
                // the prototype (non-callable), and the expression result is a callable clone.
                boolean isClosure = visibleVariables.size() > skipVariables;

                // Stack: [RuntimeScalar(codeRef)]
                mv.visitInsn(Opcodes.DUP);
                // Stack: [codeRef, codeRef]
                mv.visitLdcInsn(ctx.symbolTable.getCurrentPackage());
                mv.visitInsn(Opcodes.SWAP);
                // Stack: [codeRef, pkg, codeRef]
                mv.visitInsn(isClosure ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                // Stack: [codeRef, pkg, codeRef, isClosure]
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/perlmodule/Attributes",
                        "runtimeDispatchModifyCodeAttributes",
                        "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Z)V",
                        false);
                // Stack: [codeRef] (codeRef.value now points to clone if isClosure)
            }
        }

        // PadWalker::peek_sub must also see lexicals declared by anonymous
        // subs. Named subs get this metadata from SubroutineParser, while
        // anonymous subs are materialized here at runtime.
        mv.visitLdcInsn(declaredLexicalNames.size());
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        int declaredNameIndex = 0;
        for (String variableName : declaredLexicalNames) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(declaredNameIndex++);
            mv.visitLdcInsn(variableName);
            mv.visitInsn(Opcodes.AASTORE);
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "attachLexicalVariableNames",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;[Ljava/lang/String;)"
                        + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);

        if (tracksRuntimeRegexLexicals) {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "markRuntimeRegexLexicals",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }

        if (directLeafIntegerAddition) {
            mv.visitLdcInsn(directLeafCaptureNames.size());
            mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
            for (int i = 0; i < directLeafCaptureNames.size(); i++) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn(i);
                mv.visitLdcInsn(directLeafCaptureNames.get(i));
                mv.visitInsn(Opcodes.AASTORE);
            }
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "markDirectLeafIntegerAddition",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;[Ljava/lang/String;)"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }

        // A noncapturing anonymous CV is a literal template owned by this
        // optree, even after its result is stored and later cleared.
        if ((node.name == null || node.name.equals("<anon>"))
                && (visibleVariables.size() <= skipVariables
                    || node.getBooleanAnnotation("lexicalLiteralConstantCv"))) {
            boolean hasPadConstants = subCtx.javaClassInfo.padConstants != null
                    && !subCtx.javaClassInfo.padConstants.isEmpty();
            boolean hasEmbeddedPadConstants = !subCtx.javaClassInfo.embeddedPadConstants.isEmpty();
            boolean reuseIdentity = !hasEvalString && !hasStateVariableDeclarations
                    && !hasPadConstants && !hasEmbeddedPadConstants;
            mv.visitInsn(reuseIdentity ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "retainActiveOptreeCodeTemplate",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Z)"
                            + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        }

        // 6. Clean up the stack if context is VOID
        if (ctx.contextType == RuntimeContextType.VOID) {
            mv.visitInsn(Opcodes.POP); // Remove the RuntimeScalar object from the stack
        }

        // If the context is not VOID, the stack should contain [RuntimeScalar] (the CODE variable)
        // If the context is VOID, the stack should be empty
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("SUB end");
    }

    private static boolean exceedsModifiedUtf8ConstantLimit(String value) {
        if (value == null) {
            return false;
        }
        int encodedLength = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            encodedLength += c == 0 ? 2 : c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
            if (encodedLength > 65_535) {
                return true;
            }
        }
        return false;
    }

    /**
     * Handles the postfix `()` node, which runs a subroutine.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The binary operator node representing the apply operation.
     */
    private static void pushApplyCallContext(
            EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        emitterVisitor.pushCallContext(BooleanCallContext.callContext(
                node, emitterVisitor.ctx.contextType));
    }

    private static boolean emitApplyTarget(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        OperatorNode directCallOperator = node.left instanceof OperatorNode operator
                && operator.operator.equals("&") ? operator : null;
        boolean directIdentifierCall = node.left instanceof IdentifierNode
                && node.getBooleanAnnotation("directNamedCall");
        boolean directOperatorCall = directCallOperator != null
                && directCallOperator.operand instanceof IdentifierNode;
        if (directIdentifierCall || directOperatorCall) {
            IdentifierNode identifierNode = directIdentifierCall
                    ? (IdentifierNode) node.left
                    : (IdentifierNode) directCallOperator.operand;
            Object resolvedName = node.getAnnotation("directNamedCallName");
            if (!(resolvedName instanceof String) && directCallOperator != null) {
                resolvedName = directCallOperator.getAnnotation("directNamedCallName");
            }
            String directName = resolvedName instanceof String name
                    ? name
                    : NameNormalizer.normalizeVariableName(
                            identifierNode.name,
                            emitterVisitor.ctx.symbolTable.getCurrentPackage());
            Object parseTimeAnnotation = node.getAnnotation("parseTimeCodeRef");
            if (!(parseTimeAnnotation instanceof RuntimeScalar)
                    && directCallOperator != null) {
                parseTimeAnnotation = directCallOperator.getAnnotation("parseTimeCodeRef");
            }
            RuntimeScalar parseTimeCodeRef = parseTimeAnnotation instanceof RuntimeScalar codeRef
                    ? codeRef : null;
            Object deferredTargetAnnotation = node.getAnnotation("deferredDirectCallTarget");
            if (!(deferredTargetAnnotation instanceof RuntimeScalar)
                    && directCallOperator != null) {
                deferredTargetAnnotation = directCallOperator.getAnnotation("deferredDirectCallTarget");
            }
            RuntimeScalar deferredCallTarget =
                    deferredTargetAnnotation instanceof RuntimeScalar target
                            ? target : null;
            RuntimeScalar emissionTimeCodeRef =
                    GlobalVariable.getVisibleGlobalCodeRefForDirectCall(directName);
            // Each generated CV owns one direct-call edge.  The callsite
            // descriptor carries the parse-time target only as metadata; the
            // RuntimeCode installs an owner identity when it receives this
            // pad-constant tree.
            RuntimeScalar initialCallRef = deferredCallTarget != null
                    ? deferredCallTarget
                            : RuntimeCode.isCodeDefined(parseTimeCodeRef)
                                            ? parseTimeCodeRef
                                            : RuntimeCode.isCodeDefined(emissionTimeCodeRef)
                                                    ? emissionTimeCodeRef
                                                    : parseTimeCodeRef != null
                                                            ? parseTimeCodeRef
                                                            : emissionTimeCodeRef != null
                                                                    ? emissionTimeCodeRef
                                                                    : GlobalVariable.getGlobalCodeRefForFreshLookup(directName);
            boolean compileTimePinned = (directCallOperator != null
                    && directCallOperator.getBooleanAnnotation("directConstantCall"))
                    || parseTimeCodeRef != null
                    && RuntimeCode.isCodeDefined(parseTimeCodeRef)
                    && emissionTimeCodeRef != parseTimeCodeRef;
            boolean retainTargetIfDeletedBeforeCallsiteInstall =
                    node.getBooleanAnnotation("retainTargetIfDeletedBeforeCallsiteInstall")
                            || directCallOperator != null
                                    && directCallOperator.getBooleanAnnotation(
                                            "retainTargetIfDeletedBeforeCallsiteInstall");
            RuntimeScalar descriptor = new RuntimeScalar();
            String className = emitterVisitor.ctx.javaClassInfo.javaClassName;
            int siteIndex = emitterVisitor.ctx.javaClassInfo.addPadConstant(descriptor);
            descriptor.configureCompiledDirectCallSite(
                    directName, siteIndex, initialCallRef, compileTimePinned,
                    retainTargetIfDeletedBeforeCallsiteInstall);
            descriptor.setCompiledDirectCallHasDeferredParseOwner(
                    deferredCallTarget != null);
            descriptor.setCompiledDirectCallPinSlot(parseTimeCodeRef);
            mv.visitLdcInsn(directName);
            mv.visitLdcInsn(className);
            mv.visitLdcInsn(siteIndex);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "resolveCompiledDirectCallForActive",
                    "(Ljava/lang/String;Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else if (directIdentifierCall || directOperatorCall) {
            // The direct-call site resolver above already placed its exact
            // RuntimeScalar operand on the stack. Do not look up the package
            // slot again after namespace cleanup has replaced that slot.
        } else if (node.left instanceof OperatorNode operatorNode
                && operatorNode.operator.equals("&")
                && operatorNode.operand instanceof IdentifierNode identifierNode) {
            String name = NameNormalizer.normalizeVariableName(
                    identifierNode.name,
                    emitterVisitor.ctx.symbolTable.getCurrentPackage());
            // A named code reference is resolved when this expression runs:
            // \&name can vivify an undefined stub after an earlier runtime
            // undef, including through a whole-glob alias.
            mv.visitLdcInsn(name);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "getGlobalCodeRefForNamedReference",
                    "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
        } else {
            node.left.accept(emitterVisitor.with(RuntimeContextType.SCALAR)); // Target - left parameter: Code ref
        }

        // Dereference the scalar to get the CODE reference if needed
        // When we have &$x() the left side is OperatorNode("$") (the & is consumed by the parser)
        // We need to look up the CODE slot from the glob if the scalar contains a string.
        // Check if the left side is a scalar variable or a block containing a scalar variable
        boolean isScalarVariable = false;
        boolean isLexicalSub = false;
        OperatorNode scalarOpNode = null;
        boolean isBlockDeref = false;  // &{expr} syntax - always need to deref for symbolic refs

        if (node.left instanceof OperatorNode operatorNode && operatorNode.operator.equals("$")) {
            // This is &$var() or $var->() syntax
            isScalarVariable = true;
            scalarOpNode = operatorNode;
        } else if (node.left instanceof BlockNode blockNode) {
            // This is &{expr} syntax where expr can be:
            // - &{$var} - simple variable
            // - &{$hash{key}} - hash element
            // - &{$array[idx]} - array element
            // - &{some_expression} - any expression
            // All of these may return a string that needs to be resolved as a symbolic reference
            isBlockDeref = true;
            if (blockNode.elements.size() == 1 &&
                    blockNode.elements.get(0) instanceof OperatorNode opNode &&
                    opNode.operator.equals("$")) {
                // Specific case: &{$var}
                isScalarVariable = true;
                scalarOpNode = opNode;
            }
        }

        if (isScalarVariable && scalarOpNode != null) {
            // Check if the variable is a lexical subroutine (already a CODE reference)
            // Lexical subs have a "hiddenVarName" annotation and should not be dereferenced
            String hiddenVarName = (String) scalarOpNode.getAnnotation("hiddenVarName");
            isLexicalSub = (hiddenVarName != null);

            if (!isLexicalSub) {
                boolean strictRefs = emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(HINT_STRICT_REFS);
                if (strictRefs) {
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "codeDerefStrict",
                            "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                } else if (!strictRefs) {
                    emitterVisitor.pushCurrentPackage();
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "codeDerefNonStrict",
                            "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                            false);
                }
            }
        } else if (isBlockDeref) {
            boolean strictRefs = emitterVisitor.ctx.symbolTable.isStrictOptionEnabled(HINT_STRICT_REFS);
            if (strictRefs) {
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "codeDerefStrict",
                        "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            } else if (!strictRefs) {
                emitterVisitor.pushCurrentPackage();
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "codeDerefNonStrict",
                        "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                        false);
            }
        }

        return isScalarVariable;
    }

    static void handleApplyOperator(EmitterVisitor emitterVisitor, BinaryOperatorNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleApplyElementOperator " + node + " in context " + emitterVisitor.ctx.contextType);
        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Note: The call context is NOT stored in a local variable slot.
        // pushCallContext() emits either a compile-time constant (LDC) or loads the
        // callContext method parameter (ILOAD 2).  Both are side-effect-free and can be
        // re-emitted at the exact moment the value is needed on the JVM operand stack,
        // so there is no need to stash the int in a slot.
        //
        // Storing it in a slot would be WRONG: the pre-initialisation loop in
        // EmitterMethodCreator initialises every temporary slot to null (ACONST_NULL /
        // ASTORE) so that reference slots are never in TOP state at merge points.
        // An int slot initialised that way acquires the reference type "null" from the
        // pre-init path.  At a merge point (e.g. blockDispatcher) that is reachable from
        // both a path that executed ISTORE-callContextSlot and a path through a
        // conditional branch that skipped it, the JVM verifier sees conflicting types
        // (int vs null-reference) and throws VerifyError: "Bad local variable type".
        // This VerifyError triggers the interpreter-fallback which re-runs the main
        // script body, calling plan() a second time and causing the "tried to plan
        // twice" error in DBIx::Class torture.t (perf/reduce-apply-bytecode Phase 2).

        String subroutineName = "";
        if (node.left instanceof OperatorNode operatorNode && operatorNode.operator.equals("&")) {
            if (operatorNode.operand instanceof IdentifierNode identifierNode) {
                subroutineName = NameNormalizer.normalizeVariableName(identifierNode.name, emitterVisitor.ctx.symbolTable.getCurrentPackage());
                if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleApplyElementOperator subroutine " + subroutineName);
            }
        }

        int codeRefSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledCodeRef = codeRefSlot >= 0;
        if (!pooledCodeRef) {
            codeRefSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }
        boolean isEvalBlock = node.left instanceof SubroutineNode subNode && subNode.useTryCatch;
        boolean evaluateTargetAfterArguments = node.getBooleanAnnotation("indirectArrowCall")
                && !isEvalBlock;
        boolean isScalarVariable = false;
        if (!evaluateTargetAfterArguments) {
            isScalarVariable = emitApplyTarget(emitterVisitor, node);
            mv.visitVarInsn(Opcodes.ASTORE, codeRefSlot);
        }

        // Special handling for eval blocks: share @_ with enclosing sub directly.
        // In Perl 5, eval { } shares @_ with its enclosing sub, so shift/pop inside
        // eval { } modifies the caller's @_. We achieve this by passing the caller's
        // RuntimeArray directly instead of expanding @_ into a new array.
        // Note: use apply() not applyEval() because the eval block's own generated
        // method already has try/catch handling (useTryCatch=true). Using applyEval
        // would add a second layer that clears $@ after the block returns.
        if (isEvalBlock) {
            mv.visitVarInsn(Opcodes.ALOAD, codeRefSlot);
            mv.visitVarInsn(Opcodes.ALOAD, 1);  // caller's @_ (slot 1) - shared, not copied
            EmitVariable.materializeArguments(mv);
            pushApplyCallContext(emitterVisitor, node);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "applyEvalBlock",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);

            // A goto &sub marker must be resolved while this eval's generated
            // try/catch is active, so its eval-scope diagnostic reaches $@.
            pushApplyCallContext(emitterVisitor, node);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "resolveTailCalls",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);

            if (pooledCodeRef) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }

            if (!emitterVisitor.ctx.javaClassInfo.isSubroutineBody
                    && !emitterVisitor.ctx.javaClassInfo.isInEvalBlock
                    && emitterVisitor.ctx.javaClassInfo.findInnermostTrueLoopLabels() == null) {
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/backend/jvm/EmitSubroutine",
                        "catchTopLevelEvalLoopControl",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                        false);
            }
            emitTaggedControlFlowHandling(emitterVisitor);

            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR
                    || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE) {
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList", "scalarAndRecycle",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                mv.visitInsn(Opcodes.POP);
            }
            return;
        }

        // Special handling for &func (no parens): share @_ with caller directly.
        // In Perl 5, &func without parens shares the caller's @_ by alias,
        // so shift/pop inside the callee modifies the caller's @_.
        // We achieve this by passing the caller's RuntimeArray (slot 1) directly
        // instead of creating a new array from @_ elements.
        if (node.getBooleanAnnotation("shareCallerArgs")) {
            mv.visitVarInsn(Opcodes.ALOAD, codeRefSlot);
            mv.visitVarInsn(Opcodes.ALOAD, 1);  // caller's @_ (slot 1) - shared, not copied
            EmitVariable.materializeArguments(mv);
            pushApplyCallContext(emitterVisitor, node);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "apply",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);

            if (pooledCodeRef) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
            }

            // Registry-based non-local control flow check (for next/last/redo LABEL from closures)
            emitControlFlowCheck(emitterVisitor.ctx);
            // Direct code-reference calls can return a RuntimeControlFlowList
            // (for example \\&CORE::break). Dispatch the returned marker in
            // the caller after folding any registry action into the result.
            emitTaggedControlFlowHandling(emitterVisitor);

            if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR
                    || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE) {
                mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList", "scalarAndRecycle",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
                mv.visitInsn(Opcodes.POP);
            }
            return;
        }

        int nameSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledName = nameSlot >= 0;
        if (!pooledName) {
            nameSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }
        mv.visitLdcInsn(subroutineName);
        mv.visitVarInsn(Opcodes.ASTORE, nameSlot);

        // Keep evaluated arguments in a staging frame. A returned temporary can
        // otherwise be released before the generated call reaches applyAtLocation.
        ListNode paramList = ListNode.makeList(node.right);
        if (paramList.elements.size() >= 2
                && unwrapScalarAnonymousInvocation(paramList.elements.get(0)) instanceof BinaryOperatorNode invocation
                && "->".equals(invocation.operator)
                && invocation.left instanceof SubroutineNode
                && paramList.elements.get(1) instanceof AbstractNode lineNode
                && lineNode.getBooleanAnnotation("sourcePseudoLine")) {
            Node followingArgument = paramList.elements.size() > 2
                    ? paramList.elements.get(2) : null;
            invocation.setAnnotation("callerLineTokenOverride",
                    pseudoLineCallSiteToken(emitterVisitor.ctx.errorUtil, lineNode, followingArgument));
        }
        int argCount = paramList.elements.size();

        int argsArraySlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
        boolean pooledArgsArray = argsArraySlot >= 0;
        if (!pooledArgsArray) {
            argsArraySlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        }

        boolean stagedArguments = argCount > 0;
        if (stagedArguments) {
            if (argCount <= 5) {
                mv.visitInsn(Opcodes.ICONST_0 + argCount);
            } else if (argCount <= 127) {
                mv.visitIntInsn(Opcodes.BIPUSH, argCount);
            } else {
                mv.visitIntInsn(Opcodes.SIPUSH, argCount);
            }
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode", "newCallArguments",
                    "(ILorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)Lorg/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments;", false);
        } else {
            mv.visitFieldInsn(Opcodes.GETSTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode", "EMPTY_CALL_ARGUMENTS",
                    "[Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;");
        }
        mv.visitVarInsn(Opcodes.ASTORE, argsArraySlot);

        EmitterVisitor listVisitor = emitterVisitor.with(RuntimeContextType.LIST);
        int savedArgumentCallerLineOverride =
                emitterVisitor.ctx.javaClassInfo.callerLineTokenOverride;
        if (savedArgumentCallerLineOverride <= 0
                && node.left != null && node.left.getIndex() > 0) {
            emitterVisitor.ctx.javaClassInfo.callerLineTokenOverride = node.left.getIndex();
        }
        Label argumentsStart = stagedArguments ? new Label() : null;
        Label argumentsEnd = stagedArguments ? new Label() : null;
        Label argumentsFailure = stagedArguments ? new Label() : null;
        Label argumentsReady = stagedArguments ? new Label() : null;
        int argumentsRangeOuter = stagedArguments
                ? emitterVisitor.ctx.javaClassInfo.enterProtectedRange() : 0;
        if (stagedArguments) mv.visitLabel(argumentsStart);
        try {
            for (int index = 0; index < argCount; index++) {
                int argSlot = emitterVisitor.ctx.javaClassInfo.acquireSpillSlot();
                boolean pooledArg = argSlot >= 0;
                if (!pooledArg) {
                    argSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
                }

                Node argument = paramList.elements.get(index);
                if (argument instanceof BinaryOperatorNode slice
                        && slice.operator.equals("[")
                        && slice.left instanceof OperatorNode sigil
                        && sigil.operator.equals("@")) {
                    Dereference.handleArrayElementOperator(
                            listVisitor.with(RuntimeContextType.LVALUE), slice, "getCallArgument");
                } else {
                    Node lvalueArgument = argument;
                    while (lvalueArgument instanceof ListNode singleton
                            && singleton.elements.size() == 1) {
                        lvalueArgument = singleton.elements.getFirst();
                    }
                    boolean hashElementArgument = lvalueArgument instanceof BinaryOperatorNode access
                            && (access.operator.equals("->") || access.operator.equals("{"))
                            && access.right instanceof HashLiteralNode;
                    if (hashElementArgument) {
                        Dereference.markStoreTargetDereferences(lvalueArgument);
                    }
                    argument.accept(listVisitor);
                }
                mv.visitVarInsn(Opcodes.ASTORE, argSlot);

                if (isDirectArrayArgument(paramList.elements.get(index))) {
                    mv.visitVarInsn(Opcodes.ALOAD, argSlot);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "markDirectArrayCallArgument",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                            false);
                    mv.visitVarInsn(Opcodes.ASTORE, argSlot);
                }

                mv.visitVarInsn(Opcodes.ALOAD, argSlot);
                mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
                mv.visitInsn(Opcodes.SWAP);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments", "add",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V", false);

                if (pooledArg) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
                }
            }
        } finally {
            emitterVisitor.ctx.javaClassInfo.callerLineTokenOverride =
                    savedArgumentCallerLineOverride;
            if (stagedArguments) {
                emitterVisitor.ctx.javaClassInfo.exitProtectedRange(argumentsRangeOuter);
            }
        }
        // An indirect coderef expression runs after argument evaluation.
        // Leave it inside the same unwind region while those arguments are live.
        if (evaluateTargetAfterArguments) {
            isScalarVariable = emitApplyTarget(emitterVisitor, node);
            mv.visitVarInsn(Opcodes.ASTORE, codeRefSlot);
        }
        if (stagedArguments) {
            mv.visitLabel(argumentsEnd);
            mv.visitJumpInsn(Opcodes.GOTO, argumentsReady);
            mv.visitLabel(argumentsFailure);
            mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
            mv.visitInsn(Opcodes.SWAP);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments", "abandon",
                    "(Ljava/lang/Throwable;)Ljava/lang/Throwable;", false);
            mv.visitInsn(Opcodes.ATHROW);
            mv.visitLabel(argumentsReady);
            mv.visitTryCatchBlock(argumentsStart, argumentsEnd, argumentsFailure, null);
        }

        // Undefined direct-call diagnostics report the line containing the
        // function token, while caller() inside a successfully entered sub sees
        // the completed call expression's closing line. Keep those as two
        // separate bytecode locations.
        int errorSiteIndex = node.left != null && node.left.getIndex() > 0
                ? node.left.getIndex()
                : (node.getIndex() > 0 ? node.getIndex() : -1);
        if (errorSiteIndex > 0) {
            ByteCodeSourceMapper.setDebugInfoLineNumber(emitterVisitor.ctx, errorSiteIndex);
        }

        boolean directLeafCall = argCount == 0
                && emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR
                && isScalarVariable;
        Label directLeafFallback = directLeafCall ? new Label() : null;
        Label directLeafDone = directLeafCall ? new Label() : null;
        if (directLeafCall) {
            mv.visitVarInsn(Opcodes.ALOAD, codeRefSlot);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "tryDirectLeafIntegerAddition",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                    false);
            mv.visitInsn(Opcodes.DUP);
            mv.visitJumpInsn(Opcodes.IFNULL, directLeafFallback);
            mv.visitJumpInsn(Opcodes.GOTO, directLeafDone);
            mv.visitLabel(directLeafFallback);
            mv.visitInsn(Opcodes.POP);
        }

        mv.visitVarInsn(Opcodes.ALOAD, codeRefSlot);
        mv.visitVarInsn(Opcodes.ALOAD, nameSlot);
        Object precedingLabel = node.getAnnotation("precedingLabel");
        if (precedingLabel instanceof String label) {
            mv.visitLdcInsn(label);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
        }
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "throwIfDirectCallUndefined",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;Ljava/lang/String;)V",
                false);

        // Set debug line number to the call site. Perl reports the enclosing
        // statement's first line for ordinary multi-line calls, but literal anon
        // sub/block arguments and &-prototype calls report the block/arg line.
        Object annotatedCallerLine = node.getAnnotation("callerLineTokenOverride");
        int callSiteIndex = annotatedCallerLine instanceof Integer token && token > 0
                ? token
                : (emitterVisitor.ctx.javaClassInfo.callerLineTokenOverride > 0
                        ? emitterVisitor.ctx.javaClassInfo.callerLineTokenOverride
                        : callerLineCallSiteIndex(node,
                                emitterVisitor.ctx.javaClassInfo.statementTokenIndex));
        Object interpolatedSourceLine = node.getAnnotation("stringInterpolationSourceLine");
        Object interpolatedSourceFile = node.getAnnotation("stringInterpolationSourceFile");
        if (interpolatedSourceLine instanceof Integer sourceLine
                && sourceLine > 0
                && interpolatedSourceFile instanceof String sourceFile) {
            ByteCodeSourceMapper.setDebugInfoSourceLocation(
                    emitterVisitor.ctx, sourceFile, sourceLine);
        } else if (callSiteIndex > 0) {
            ByteCodeSourceMapper.setDebugInfoLineNumber(emitterVisitor.ctx, callSiteIndex);
        }

        mv.visitVarInsn(Opcodes.ALOAD, codeRefSlot);
        mv.visitVarInsn(Opcodes.ALOAD, nameSlot);
        mv.visitVarInsn(Opcodes.ALOAD, argsArraySlot);
        pushApplyCallContext(emitterVisitor, node);   // Push call context to stack
        String callerPackage = emitterVisitor.ctx.symbolTable.getCurrentPackage();
        String callerFile = emitterVisitor.ctx.compilerOptions.fileName;
        int callerLine = 0;
        if (emitterVisitor.ctx.errorUtil != null && callSiteIndex > 0) {
            var callerLocation = emitterVisitor.ctx.errorUtil
                    .getSourceLocationAccurate(callSiteIndex);
            callerFile = callerLocation.fileName();
            callerLine = callerLocation.lineNumber();
        }
        mv.visitLdcInsn(callerPackage == null ? "main" : callerPackage);
        mv.visitLdcInsn(callerFile == null ? "-e" : callerFile);
        mv.visitLdcInsn(callerLine);
        mv.visitLdcInsn(node.getIndex());
        mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "applyAtLocation",
                stagedArguments
                        ? "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeCode$CallArguments;ILjava/lang/String;Ljava/lang/String;IILorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;"
                        : "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;[Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;ILjava/lang/String;Ljava/lang/String;IILorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                false); // Generate an .apply() call

        if (pooledArgsArray) {
            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
        }
        if (pooledName) {
            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
        }
        if (pooledCodeRef) {
            emitterVisitor.ctx.javaClassInfo.releaseSpillSlot();
        }

        // Tagged returns control-flow handling:
        // If RuntimeCode.apply() returned a RuntimeControlFlowList marker, handle it here.
        if (ENABLE_CONTROL_FLOW_CHECKS
                && emitterVisitor.ctx.javaClassInfo.returnLabel != null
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

            int belowResultStackLevel = 0;
            JavaClassInfo.SpillRef[] baseSpills = new JavaClassInfo.SpillRef[0];

            // Store result in temp slot
            mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);

            // If the caller kept values on the JVM operand stack below the call result (e.g. a left operand),
            // spill them now so control-flow propagation can jump to returnLabel with an empty stack.
            for (int i = belowResultStackLevel - 1; i >= 0; i--) {
                baseSpills[i] = emitterVisitor.ctx.javaClassInfo.acquireSpillRefOrAllocate(emitterVisitor.ctx.symbolTable);
                emitterVisitor.ctx.javaClassInfo.storeSpillRef(mv, baseSpills[i]);
            }

            // Fast path: check if the result is any kind of control flow marker.
            // This is the common case (no control flow) — branch skips everything below.
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "isNonLocalGoto",
                    "()Z",
                    false);
            mv.visitJumpInsn(Opcodes.IFEQ, notControlFlow);

            // A control-flow marker was returned.  It might be TAILCALL (goto &sub),
            // LAST/NEXT/REDO/GOTO, or RETURN.  Resolve any TAILCALL chain first, then
            // re-check whether the final result still carries a marker that the
            // block-level dispatcher needs to handle.
            // Keeping resolveTailCalls() inside this branch means the common case
            // (no control flow) incurs zero extra overhead.  (Phase 2 of
            // perf/reduce-apply-bytecode.)
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
            pushApplyCallContext(emitterVisitor, node);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "resolveTailCalls",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);

            // Re-check: a TAILCALL chain may have ended in a normal return.
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeList",
                    "isNonLocalGoto",
                    "()Z",
                    false);
            mv.visitJumpInsn(Opcodes.IFEQ, notControlFlow);

            // Still a marker (LAST/NEXT/REDO/GOTO/RETURN) — dispatch it.
            mv.visitJumpInsn(Opcodes.GOTO, blockDispatcher);

            // Not a control flow marker - load it back and continue
            mv.visitLabel(notControlFlow);
            for (JavaClassInfo.SpillRef ref : baseSpills) {
                if (ref != null) {
                    emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, ref);
                    emitterVisitor.ctx.javaClassInfo.releaseSpillRef(ref);
                }
            }
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);

            // If this is the first use of this dispatcher, emit it now
            // We need to skip over it in the normal flow
            if (isFirstUse) {
                Label skipDispatcher = new Label();
                mv.visitJumpInsn(Opcodes.GOTO, skipDispatcher);
                emitBlockDispatcher(mv, emitterVisitor, blockDispatcher, baseSpills);
                mv.visitLabel(skipDispatcher);
            }
        }

        if (emitterVisitor.ctx.contextType == RuntimeContextType.SCALAR
                || emitterVisitor.ctx.contextType == RuntimeContextType.LVALUE) {
            // Transform the value in the stack to RuntimeScalar
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.jvmFrameStateSlot);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/RuntimeList", "scalarAndRecycle", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        } else if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            mv.visitInsn(Opcodes.POP);
        }
        if (directLeafCall) {
            mv.visitLabel(directLeafDone);
        }
    }

    private static boolean isDirectLeafIntegerAddition(Node block, Set<String> captures,
                                                        ArrayList<String> captureNames) {
        if (!(block instanceof BlockNode body) || body.elements == null
                || body.elements.size() != 1 || captures.isEmpty()) return false;
        Node expression = body.elements.getFirst();
        if (expression instanceof OperatorNode operator && "return".equals(operator.operator)
                && operator.operand instanceof ListNode list && list.elements != null
                && list.elements.size() == 1) {
            expression = list.elements.getFirst();
        }
        Set<String> leaves = new HashSet<>();
        return isDirectLeafIntegerAdditionExpression(expression, captures, leaves, captureNames);
    }

    private static boolean isDirectLeafIntegerAdditionExpression(Node node, Set<String> captures,
                                                                   Set<String> leaves,
                                                                   ArrayList<String> captureNames) {
        if (node instanceof OperatorNode operator && "$".equals(operator.operator)
                && operator.operand instanceof IdentifierNode identifier) {
            String name = "$" + identifier.name;
            if (!captures.contains(name) || !leaves.add(name)) return false;
            captureNames.add(name);
            return true;
        }
        if (node instanceof BinaryOperatorNode binary && "+".equals(binary.operator)) {
            return isDirectLeafIntegerAdditionExpression(binary.left, captures, leaves, captureNames)
                    && isDirectLeafIntegerAdditionExpression(binary.right, captures, leaves, captureNames);
        }
        return false;
    }

    private static int callerLineCallSiteIndex(BinaryOperatorNode node, int statementTokenIndex) {
        // List prototypes consume the complete argument list as one operation.
        // When the final argument is an anonymous declaration callback, Perl's
        // caller metadata records that callback's line (as used by DSLs such as
        // Resource::Silo), rather than the start of the enclosing statement.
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
        // Perl's COP records the start of the call statement. An anonymous
        // subroutine argument must not move caller() to the argument's line.
        return statementTokenIndex > 0 ? statementTokenIndex : expressionStartIndex(node);
    }

    private static int expressionStartIndex(BinaryOperatorNode node) {
        if (node.left != null && node.left.getIndex() > 0) {
            return node.left.getIndex();
        }
        return node.getIndex() > 0 ? node.getIndex() : -1;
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

    private static int sourceArgumentStart(AbstractNode node) {
        Object annotated = node.getAnnotation("argumentStartIndex");
        return annotated instanceof Integer token && token > 0 ? token : node.getIndex();
    }

    /**
     * Handles the `__SUB__` operator, which refers to the current subroutine.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The operator node representing the `__SUB__` operation.
     */
    static void handleSelfCallOperator(EmitterVisitor emitterVisitor, OperatorNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("handleSelfCallOperator " + node + " in context " + emitterVisitor.ctx.contextType);

        MethodVisitor mv = emitterVisitor.ctx.mv;

        String className = emitterVisitor.ctx.javaClassInfo.javaClassName;

        // Load 'this' (the current RuntimeCode instance)
        mv.visitVarInsn(Opcodes.ALOAD, 0); // Assuming 'this' is at index 0

        // Retrieve this.__SUB__
        mv.visitFieldInsn(Opcodes.GETFIELD,
                className,    // The class containing the field (e.g., "com/example/MyClass")
                "__SUB__",     // Field name
                "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");    // Field descriptor

        // Create a Perl undef if the value in the stack is null
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "selfReferenceMaybeNull",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);

        // Now we have a RuntimeScalar representing the current subroutine (__SUB__)
        EmitOperator.handleVoidContext(emitterVisitor);
    }

    /**
     * Emits bytecode to check if a RuntimeList returned from a subroutine call
     * is marked with control flow information (last/next/redo/goto/tail call).
     * If marked, cleans the stack and jumps to returnLabel.
     * <p>
     * Pattern:
     * DUP                          // Duplicate result for test
     * INVOKEVIRTUAL isNonLocalGoto // Check if marked
     * IFNE handleControlFlow       // Jump if marked
     * POP                          // Discard duplicate
     * // Continue with result on stack
     * <p>
     * handleControlFlow:
     * ASTORE temp                // Save marked result
     * emitPopInstructions(0)     // Clean stack
     * ALOAD temp                 // Load marked result
     * GOTO returnLabel           // Jump to return point
     *
     * @param ctx The emitter context
     */
    private static void emitControlFlowCheck(EmitterContext ctx) {
        // After a subroutine call, check if non-local control flow was registered
        // This enables next/last/redo LABEL to work from inside closures
        //
        // APPROACH: Use a helper method to simplify the control flow
        // Instead of complex branching with TABLESWITCH or multiple IFs,
        // call a single helper method that does all the checking and returns
        // either the original result or a marked RuntimeControlFlowList

        // Stack: [RuntimeList result]

        // Check the registry for any pending control flow
        // Get the innermost loop labels (if we're inside a loop)
        LoopLabels innermostLoop = ctx.javaClassInfo.getInnermostLoopLabels();

        if (innermostLoop != null) {
            // We're inside a loop - check if non-local control flow was registered
            // Call helper: RuntimeControlFlowRegistry.checkAndWrapIfNeeded(result, labelName)
            // Returns: either the original result or a marked RuntimeControlFlowList

            // Stack: [RuntimeList result]

            // Push the label name (or null if no label)
            if (innermostLoop.labelName != null) {
                ctx.mv.visitLdcInsn(innermostLoop.labelName);
            } else {
                ctx.mv.visitInsn(Opcodes.ACONST_NULL);
            }

            // Call: RuntimeList result = RuntimeControlFlowRegistry.checkAndWrapIfNeeded(result, labelName)
            // This method checks the registry and returns either:
            // - The original result if no action (action == 0)
            // - A marked RuntimeControlFlowList if action detected
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowRegistry",
                    "checkAndWrapIfNeeded",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            // Stack: [RuntimeList result_or_marked]

            // No branching needed! The helper method handles everything.
            // The result is either the original or a marked list.
            // The loop level will check if it's marked and handle it.
        }
        // If not inside a loop, don't check registry (result stays on stack)
    }

    public static RuntimeList catchTopLevelEvalLoopControl(RuntimeList result) {
        if (result instanceof RuntimeControlFlowList cfl
                && cfl.marker.label == null
                && (cfl.marker.type == ControlFlowType.LAST
                    || cfl.marker.type == ControlFlowType.NEXT
                    || cfl.marker.type == ControlFlowType.REDO)) {
            GlobalVariable.setGlobalVariable("main::@", cfl.marker.buildErrorMessage());
            return new RuntimeList();
        }
        return result;
    }

    private static boolean isSpecialBlockSub(SubroutineNode node) {
        if (!(node.block instanceof BlockNode bn) || bn.elements.isEmpty()) {
            return false;
        }
        Node first = bn.elements.getFirst();
        return first instanceof BinaryOperatorNode assign
                && "=".equals(assign.operator)
                && assign.left instanceof OperatorNode localOp
                && "local".equals(localOp.operator)
                && localOp.operand instanceof OperatorNode dollarOp
                && "$".equals(dollarOp.operator)
                && dollarOp.operand instanceof IdentifierNode id
                && GlobalContext.GLOBAL_PHASE.equals(id.name);
    }

    /** Emits the ordinary tagged-return dispatcher for a result on the stack. */
    static void emitTaggedControlFlowHandling(EmitterVisitor emitterVisitor) {
        MethodVisitor mv = emitterVisitor.ctx.mv;
        if (!ENABLE_CONTROL_FLOW_CHECKS
                || emitterVisitor.ctx.javaClassInfo.returnLabel == null
                || emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot < 0) {
            return;
        }

        emitterVisitor.ctx.javaClassInfo.ensureGotoCollections();
        String loopStateSignature = emitterVisitor.ctx.javaClassInfo.getLoopStateSignature();
        Label blockDispatcher =
                emitterVisitor.ctx.javaClassInfo.blockDispatcherLabels.get(emitterVisitor.ctx.javaClassInfo.blockDispatcherKey(loopStateSignature));
        boolean isFirstUse = blockDispatcher == null;
        if (isFirstUse) {
            blockDispatcher = new Label();
            emitterVisitor.ctx.javaClassInfo.blockDispatcherLabels.put(
                    emitterVisitor.ctx.javaClassInfo.blockDispatcherKey(loopStateSignature), blockDispatcher);
        }

        Label notControlFlow = new Label();
        JavaClassInfo.SpillRef[] baseSpills = new JavaClassInfo.SpillRef[0];
        mv.visitVarInsn(
                Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
        mv.visitVarInsn(
                Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeList",
                "isNonLocalGoto",
                "()Z",
                false);
        mv.visitJumpInsn(Opcodes.IFEQ, notControlFlow);

        mv.visitVarInsn(
                Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
        emitterVisitor.pushCallContext();
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "resolveTailCalls",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                false);
        mv.visitVarInsn(
                Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
        mv.visitVarInsn(
                Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeList",
                "isNonLocalGoto",
                "()Z",
                false);
        mv.visitJumpInsn(Opcodes.IFEQ, notControlFlow);
        mv.visitJumpInsn(Opcodes.GOTO, blockDispatcher);

        mv.visitLabel(notControlFlow);
        mv.visitVarInsn(
                Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
        if (isFirstUse) {
            Label skipDispatcher = new Label();
            mv.visitJumpInsn(Opcodes.GOTO, skipDispatcher);
            emitBlockDispatcher(mv, emitterVisitor, blockDispatcher, baseSpills);
            mv.visitLabel(skipDispatcher);
        }
    }

    /**
     * Emits the block-level dispatcher code that handles control flow for all call sites
     * with the same visible loop state.
     *
     * @param mv              MethodVisitor to emit bytecode
     * @param emitterVisitor  The emitter visitor context
     * @param blockDispatcher The label for this block dispatcher
     * @param baseSpills      Array of spill references that need to be cleaned up
     */
    static void emitBlockDispatcher(MethodVisitor mv, EmitterVisitor emitterVisitor,
                                            Label blockDispatcher, JavaClassInfo.SpillRef[] baseSpills) {
        Label propagateToCaller = new Label();
        Label checkLoopLabels = new Label();
        Label handleHigherOrdinals = new Label();

        // Entry point for block dispatcher
        mv.visitLabel(blockDispatcher);

        // Get control flow type ordinal into controlFlowActionSlot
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
        mv.visitVarInsn(Opcodes.ISTORE, emitterVisitor.ctx.javaClassInfo.controlFlowActionSlot);

        // Only handle LAST/NEXT/REDO locally (ordinals 0/1/2). Others go to handleHigherOrdinals.
        mv.visitVarInsn(Opcodes.ILOAD, emitterVisitor.ctx.javaClassInfo.controlFlowActionSlot);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, handleHigherOrdinals);

        // Check each visible loop label
        mv.visitLabel(checkLoopLabels);
        for (LoopLabels loopLabels : emitterVisitor.ctx.javaClassInfo.loopLabelStack) {
            Label nextLoopCheck = new Label();

            // A switch-only continue is consumed by the nearest when-clause
            // boundary. It must not fall through to the synthetic given loop
            // (which would skip the remaining statements in the given body),
            // nor should ordinary next select the when block as a loop.
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "isSwitchContinue", "()Z", false);
            if (loopLabels.switchContinueTarget) {
                mv.visitJumpInsn(Opcodes.IFEQ, nextLoopCheck);
            } else {
                mv.visitJumpInsn(Opcodes.IFNE, nextLoopCheck);
            }

            // if (!marked.matchesLabel(loopLabels.labelName)) continue;
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
            if (loopLabels.labelName != null) {
                mv.visitLdcInsn(loopLabels.labelName);
            } else {
                mv.visitInsn(Opcodes.ACONST_NULL);
            }
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "matchesLabel",
                    "(Ljava/lang/String;)Z",
                    false);
            mv.visitJumpInsn(Opcodes.IFEQ, nextLoopCheck);

            // Match found: dispatch based on type
            Label checkNext = new Label();
            Label checkRedo = new Label();

            // if (type == LAST (0)) goto lastLabel
            mv.visitVarInsn(Opcodes.ILOAD, emitterVisitor.ctx.javaClassInfo.controlFlowActionSlot);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, checkNext);
            EmitControlFlow.emitLoopControlScopeCleanupForDispatcher(
                    emitterVisitor.ctx, loopLabels, true);
            if (loopLabels.lastLabel == emitterVisitor.ctx.javaClassInfo.returnLabel) {
                mv.visitJumpInsn(Opcodes.GOTO, propagateToCaller);
            } else {
                if (loopLabels.nonLocalLastResultSlot >= 0) {
                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);
                    mv.visitVarInsn(Opcodes.ASTORE, loopLabels.nonLocalLastResultSlot);
                }
                if (loopLabels.context != RuntimeContextType.VOID) {
                    EmitOperator.emitUndef(mv);
                }
                mv.visitJumpInsn(Opcodes.GOTO, loopLabels.lastLabel);
            }

            // if (type == NEXT (1)) goto nextLabel
            mv.visitLabel(checkNext);
            mv.visitVarInsn(Opcodes.ILOAD, emitterVisitor.ctx.javaClassInfo.controlFlowActionSlot);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, checkRedo);
            EmitControlFlow.emitLoopControlScopeCleanupForDispatcher(
                    emitterVisitor.ctx, loopLabels, false);
            if (loopLabels.nextLabel == emitterVisitor.ctx.javaClassInfo.returnLabel) {
                mv.visitJumpInsn(Opcodes.GOTO, propagateToCaller);
            } else {
                if (loopLabels.context != RuntimeContextType.VOID) {
                    EmitOperator.emitUndef(mv);
                }
                mv.visitJumpInsn(Opcodes.GOTO, loopLabels.nextLabel);
            }

            // if (type == REDO (2)) goto redoLabel
            mv.visitLabel(checkRedo);
            EmitControlFlow.emitLoopControlScopeCleanupForDispatcher(
                    emitterVisitor.ctx, loopLabels, false);
            if (loopLabels.redoLabel == emitterVisitor.ctx.javaClassInfo.returnLabel) {
                mv.visitJumpInsn(Opcodes.GOTO, propagateToCaller);
            } else {
                mv.visitJumpInsn(Opcodes.GOTO, loopLabels.redoLabel);
            }

            mv.visitLabel(nextLoopCheck);
        }

        // No loop match; propagate to caller
        mv.visitJumpInsn(Opcodes.GOTO, propagateToCaller);

        // Handle higher ordinals (GOTO=3, TAILCALL=4, RETURN=5)
        mv.visitLabel(handleHigherOrdinals);
        // A goto from a nested subroutine is represented by a tagged return.
        // Consume it only where the target is lexically visible; otherwise it
        // must continue propagating to an enclosing block.
        Label notGoto = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, emitterVisitor.ctx.javaClassInfo.controlFlowActionSlot);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, notGoto);
        if (emitterVisitor.ctx.javaClassInfo.gotoLabelStack != null)
        for (GotoLabels gotoLabels : emitterVisitor.ctx.javaClassInfo.gotoLabelStack) {
            if (gotoLabels.pendingEntry) continue;
            Label nextGotoCheck = new Label();
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
            mv.visitTypeInsn(Opcodes.CHECKCAST,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "getControlFlowLabel", "()Ljava/lang/String;", false);
            mv.visitLdcInsn(gotoLabels.labelName);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                    "(Ljava/lang/Object;)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, nextGotoCheck);
            for (JavaClassInfo.SpillRef ref : baseSpills) {
                if (ref != null) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillRef(ref);
                }
            }
            mv.visitJumpInsn(Opcodes.GOTO, gotoLabels.gotoLabel);
            mv.visitLabel(nextGotoCheck);
        }
        mv.visitLabel(notGoto);
        if (!emitterVisitor.ctx.javaClassInfo.isMapGrepBlock) {
            // In a normal subroutine: consume RETURN markers by unwrapping the return value.
            // This is where a non-local return from a map/grep block gets consumed.
            Label notReturn = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, emitterVisitor.ctx.javaClassInfo.controlFlowActionSlot);
            mv.visitLdcInsn(5);  // RETURN.ordinal() = 5
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, notReturn);

            // It's RETURN: unwrap the return value and use it as the subroutine's return value
            for (JavaClassInfo.SpillRef ref : baseSpills) {
                if (ref != null) {
                    emitterVisitor.ctx.javaClassInfo.releaseSpillRef(ref);
                }
            }
            mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                    "getReturnValue",
                    "()Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;",
                    false);
            mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.returnValueSlot);
            mv.visitJumpInsn(Opcodes.GOTO, emitterVisitor.ctx.javaClassInfo.returnLabel);

            mv.visitLabel(notReturn);
        }
        // For map/grep blocks or non-RETURN markers: propagate to caller
        // (fall through to propagateToCaller)

        // Propagate: jump to returnLabel with the marked list
        mv.visitLabel(propagateToCaller);
        for (JavaClassInfo.SpillRef ref : baseSpills) {
            if (ref != null) {
                emitterVisitor.ctx.javaClassInfo.releaseSpillRef(ref);
            }
        }
        mv.visitVarInsn(Opcodes.ALOAD, emitterVisitor.ctx.javaClassInfo.controlFlowTempSlot);
        mv.visitVarInsn(Opcodes.ASTORE, emitterVisitor.ctx.javaClassInfo.returnValueSlot);
        mv.visitJumpInsn(Opcodes.GOTO, emitterVisitor.ctx.javaClassInfo.returnLabel);
    }

    private static boolean isDirectArrayArgument(Node node) {
        return node instanceof OperatorNode operator && "@".equals(operator.operator)
                && operator.operand instanceof IdentifierNode;
    }

    private static void emitFunctionParametersMetadata(MethodVisitor mv, Node block) {
        if (!(block instanceof AbstractNode abstractNode)
                || !(abstractNode.getAnnotation("signatureKeyword") instanceof String keyword)) {
            return;
        }
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(keyword);
        Object subName = abstractNode.getAnnotation("signatureSubName");
        if (subName instanceof String name) mv.visitLdcInsn(name);
        else mv.visitInsn(Opcodes.ACONST_NULL);
        emitSignatureNames(mv, abstractNode, "signatureInvocants");
        emitSignatureNames(mv, abstractNode, "signaturePositionalRequired");
        emitSignatureNames(mv, abstractNode, "signaturePositionalOptional");
        emitSignatureNames(mv, abstractNode, "signatureNamedRequired");
        emitSignatureNames(mv, abstractNode, "signatureNamedOptional");
        emitSignatureNames(mv, abstractNode, "signatureNamedParams");
        emitSignatureNames(mv, abstractNode, "signatureRequiredNamedParams");
        Object positionalCount = abstractNode.getAnnotation("signaturePositionalCount");
        mv.visitLdcInsn(positionalCount instanceof Integer count ? count : 0);
        emitSignatureString(mv, abstractNode.getAnnotation("signatureSlurpySigil"));
        emitSignatureString(mv, abstractNode.getAnnotation("signatureSlurpyName"));
        emitSignatureMap(mv, abstractNode.getAnnotation("signatureParameterTypes"));
        emitSignatureMap(mv, abstractNode.getAnnotation("signatureParameterTypeObjectVariables"));
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "attachFunctionParametersMetadata",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Ljava/lang/String;Ljava/lang/String;"
                        + "[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;"
                        + "[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;ILjava/lang/String;"
                        + "Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)"
                        + "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitSignatureNames(MethodVisitor mv, AbstractNode node, String annotation) {
        Object value = node.getAnnotation(annotation);
        java.util.List<?> names = value instanceof java.util.List<?> list ? list : java.util.List.of();
        mv.visitLdcInsn(names.size());
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        for (int i = 0; i < names.size(); i++) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(i);
            mv.visitLdcInsn(String.valueOf(names.get(i)));
            mv.visitInsn(Opcodes.AASTORE);
        }
    }

    private static void emitSignatureMap(MethodVisitor mv, Object value) {
        java.util.Map<?, ?> values = value instanceof java.util.Map<?, ?> map ? map : java.util.Map.of();
        mv.visitLdcInsn(values.size() * 2);
        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
        int index = 0;
        for (var entry : values.entrySet()) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(index++);
            mv.visitLdcInsn(String.valueOf(entry.getKey()));
            mv.visitInsn(Opcodes.AASTORE);
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(index++);
            mv.visitLdcInsn(String.valueOf(entry.getValue()));
            mv.visitInsn(Opcodes.AASTORE);
        }
    }

    private static void emitSignatureString(MethodVisitor mv, Object value) {
        if (value instanceof String text) mv.visitLdcInsn(text);
        else mv.visitInsn(Opcodes.ACONST_NULL);
    }
}
