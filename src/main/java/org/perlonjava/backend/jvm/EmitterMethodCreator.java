package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.*;
import org.objectweb.asm.util.CheckClassAdapter;
import org.objectweb.asm.util.Printer;
import org.objectweb.asm.util.TraceClassVisitor;
import org.perlonjava.backend.bytecode.BytecodeCompiler;
import org.perlonjava.backend.bytecode.Disassemble;
import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.TempLocalCountVisitor;
import org.perlonjava.frontend.astnode.BlockNode;
import org.perlonjava.frontend.astnode.CompilerFlagNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.SubroutineNode;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.runtimetypes.*;

import java.io.PrintWriter;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * EmitterMethodCreator is a utility class that uses the ASM library to dynamically generate Java
 * classes with specific methods. It is designed to create classes with methods that can be used for
 * runtime evaluation of expressions or statements in a simulated Perl environment.
 */
public class EmitterMethodCreator implements Opcodes {

    // Feature flags for control flow implementation
    // Set to true to enable tail call trampoline (Phase 3)
    private static final boolean ENABLE_TAILCALL_TRAMPOLINE = true;

    // Set to true to enable debug output for control flow
    private static final boolean DEBUG_CONTROL_FLOW = false;
    // Feature flag for interpreter fallback (enabled by default, can be disabled)
    private static final boolean USE_INTERPRETER_FALLBACK =
            System.getenv("JPERL_DISABLE_INTERPRETER_FALLBACK") == null;
    private static final boolean SHOW_FALLBACK =
            System.getenv("JPERL_SHOW_FALLBACK") != null;
    /**
     * When true, bypass {@link org.perlonjava.frontend.analysis.CleanupNeededVisitor}
     * and always emit the full scope-exit cleanup sequence. Escape hatch
     * for debugging suspected correctness regressions introduced by the
     * cleanup-skip fast path. Set {@code JPERL_FORCE_CLEANUP=1} to enable.
     */
    private static final boolean FORCE_CLEANUP =
            System.getenv("JPERL_FORCE_CLEANUP") != null;
    // Cache additional compile-time debug env vars. These were previously
    // read with System.getenv() on every method compilation; the native
    // lookup is ~200ns per call and added up across thousands of compiled
    // subs during module load.
    private static final boolean COALESCE_LOCAL_SLOTS =
            System.getenv("JPERL_DISABLE_SLOT_COALESCING") == null;
    private static final boolean ASM_DEBUG =
            System.getenv("JPERL_ASM_DEBUG") != null;
    private static final String ASM_DEBUG_CLASS_FILTER =
            System.getenv("JPERL_ASM_DEBUG_CLASS");
    private static final String BYTECODE_SIZE_DEBUG =
            System.getenv("JPERL_BYTECODE_SIZE_DEBUG");
    private static final int SPILL_SLOT_COUNT;
    static {
        String s = System.getenv("JPERL_SPILL_SLOTS");
        SPILL_SLOT_COUNT = (s != null) ? Integer.parseInt(s) : 16;
    }
    // Number of local variables to skip when processing a closure (this, @_, wantarray)
    public static final int skipVariables = 3;
    // Counter for generating unique class names
    public static final AtomicInteger classCounter = new AtomicInteger(0);

    // Generate a unique internal class name
    public static String generateClassName() {
        return "org/perlonjava/anon" + classCounter.getAndIncrement();
    }

    private static String insnToString(AbstractInsnNode n) {
        if (n == null) {
            return "<null>";
        }
        int op = n.getOpcode();
        String opName = (op >= 0 && op < Printer.OPCODES.length) ? Printer.OPCODES[op] : "<no-opcode>";

        if (n instanceof org.objectweb.asm.tree.VarInsnNode vn) {
            return opName + " " + vn.var;
        }
        if (n instanceof org.objectweb.asm.tree.MethodInsnNode mn) {
            return opName + " " + mn.owner + "." + mn.name + mn.desc;
        }
        if (n instanceof org.objectweb.asm.tree.FieldInsnNode fn) {
            return opName + " " + fn.owner + "." + fn.name + " : " + fn.desc;
        }
        if (n instanceof org.objectweb.asm.tree.TypeInsnNode tn) {
            return opName + " " + tn.desc;
        }
        if (n instanceof org.objectweb.asm.tree.LdcInsnNode ln) {
            return opName + " " + ln.cst;
        }
        if (n instanceof org.objectweb.asm.tree.IntInsnNode in) {
            return opName + " " + in.operand;
        }
        if (n instanceof org.objectweb.asm.tree.IincInsnNode ii) {
            return opName + " " + ii.var + " " + ii.incr;
        }
        if (n instanceof org.objectweb.asm.tree.LineNumberNode ln) {
            return "LINE " + ln.line;
        }
        if (n instanceof org.objectweb.asm.tree.LabelNode) {
            return "LABEL";
        }
        if (n instanceof org.objectweb.asm.tree.JumpInsnNode) {
            return opName + " <label>";
        }
        return opName;
    }

    private static void debugAnalyzeWithBasicInterpreter(ClassReader cr, PrintWriter out) {
        try {
            ClassNode cn = new ClassNode();
            cr.accept(cn, ClassReader.EXPAND_FRAMES);
            for (Object m : cn.methods) {
                MethodNode mn = (MethodNode) m;
                try {
                    Analyzer<BasicValue> analyzer = new Analyzer<>(new BasicInterpreter());
                    analyzer.analyze(cn.name, mn);
                } catch (AnalyzerException ae) {
                    int insnIndex = (ae.node != null) ? mn.instructions.indexOf(ae.node) : -1;
                    if (insnIndex < 0) {
                        try {
                            String msg = String.valueOf(ae);
                            int atPos = msg.indexOf("Error at instruction ");
                            if (atPos >= 0) {
                                int start = atPos + "Error at instruction ".length();
                                int end = start;
                                while (end < msg.length() && Character.isDigit(msg.charAt(end))) {
                                    end++;
                                }
                                if (end > start) {
                                    insnIndex = Integer.parseInt(msg.substring(start, end));
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    out.println("BasicInterpreter failure in " + cn.name + "." + mn.name + mn.desc + " at instruction " + insnIndex);
                    if (insnIndex >= 0) {
                        int from = Math.max(0, insnIndex - 10);
                        int to = Math.min(mn.instructions.size() - 1, insnIndex + 10);
                        for (int i = from; i <= to; i++) {
                            org.objectweb.asm.tree.AbstractInsnNode n = mn.instructions.get(i);
                            if (n instanceof org.objectweb.asm.tree.JumpInsnNode j) {
                                int target = mn.instructions.indexOf(j.label);
                                out.println("  [" + i + "] " + insnToString(n) + " -> [" + target + "]");
                            } else {
                                out.println("  [" + i + "] " + insnToString(n));
                            }
                        }

                        org.objectweb.asm.tree.AbstractInsnNode failing = mn.instructions.get(insnIndex);
                        if (failing instanceof org.objectweb.asm.tree.JumpInsnNode j) {
                            int target = mn.instructions.indexOf(j.label);
                            if (target >= 0) {
                                out.println("  --- jump target window: [" + target + "] ---");
                                int tFrom = Math.max(0, target - 10);
                                int tTo = Math.min(mn.instructions.size() - 1, target + 10);
                                for (int i = tFrom; i <= tTo; i++) {
                                    org.objectweb.asm.tree.AbstractInsnNode n = mn.instructions.get(i);
                                    if (n instanceof org.objectweb.asm.tree.JumpInsnNode tj) {
                                        int tTarget = mn.instructions.indexOf(tj.label);
                                        out.println("  [" + i + "] " + insnToString(n) + " -> [" + tTarget + "]");
                                    } else {
                                        out.println("  [" + i + "] " + insnToString(n));
                                    }
                                }

                                out.println("  --- other predecessors targeting [" + target + "] ---");
                                java.util.ArrayList<Integer> predecessors = new java.util.ArrayList<>();
                                for (int i = 0; i < mn.instructions.size(); i++) {
                                    if (i == insnIndex) {
                                        continue;
                                    }
                                    org.objectweb.asm.tree.AbstractInsnNode n = mn.instructions.get(i);
                                    if (n instanceof org.objectweb.asm.tree.JumpInsnNode pj && pj.label == j.label) {
                                        out.println("  [" + i + "] " + insnToString(n) + " -> [" + target + "]");
                                        predecessors.add(i);
                                    }
                                }

                                try {
                                    Analyzer<BasicValue> analyzer = new Analyzer<>(new BasicInterpreter());
                                    try {
                                        analyzer.analyze(cn.name, mn);
                                    } catch (AnalyzerException ignored) {
                                    }

                                    org.objectweb.asm.tree.analysis.Frame<BasicValue>[] frames = analyzer.getFrames();

                                    org.objectweb.asm.tree.analysis.Frame<SourceValue>[] sourceFrames = null;
                                    try {
                                        Analyzer<SourceValue> sourceAnalyzer = new Analyzer<>(new SourceInterpreter());
                                        try {
                                            sourceAnalyzer.analyze(cn.name, mn);
                                        } catch (AnalyzerException ignored) {
                                        }
                                        sourceFrames = sourceAnalyzer.getFrames();
                                    } catch (Throwable ignored) {
                                    }
                                    java.util.ArrayList<Integer> framePoints = new java.util.ArrayList<>();
                                    framePoints.add(insnIndex);
                                    framePoints.add(target);
                                    framePoints.addAll(predecessors);

                                    out.println("  --- frame stack sizes (if available) ---");
                                    for (Integer idx : framePoints) {
                                        if (idx == null || idx < 0 || idx >= frames.length) {
                                            continue;
                                        }
                                        org.objectweb.asm.tree.analysis.Frame<BasicValue> f = frames[idx];
                                        if (f == null) {
                                            out.println("  [" + idx + "] <no frame>");
                                            continue;
                                        }
                                        out.println("  [" + idx + "] stack=" + f.getStackSize() + " locals=" + f.getLocals());
                                        for (int s = 0; s < f.getStackSize(); s++) {
                                            out.println("    stack[" + s + "]=" + f.getStack(s));
                                        }

                                        if (sourceFrames != null && idx >= 0 && idx < sourceFrames.length) {
                                            org.objectweb.asm.tree.analysis.Frame<SourceValue> sf = sourceFrames[idx];
                                            if (sf != null) {
                                                out.println("    --- stack sources at [" + idx + "] ---");
                                                java.util.LinkedHashSet<Integer> sourceInsnsToPrint = new java.util.LinkedHashSet<>();
                                                for (int s = 0; s < sf.getStackSize(); s++) {
                                                    SourceValue sv = sf.getStack(s);
                                                    if (sv == null || sv.insns == null) {
                                                        continue;
                                                    }
                                                    java.util.ArrayList<Integer> srcIdxs = new java.util.ArrayList<>();
                                                    for (org.objectweb.asm.tree.AbstractInsnNode src : sv.insns) {
                                                        int si = mn.instructions.indexOf(src);
                                                        if (si >= 0) {
                                                            srcIdxs.add(si);
                                                            sourceInsnsToPrint.add(si);
                                                        }
                                                    }
                                                    if (!srcIdxs.isEmpty()) {
                                                        out.println("      stack[" + s + "] sources=" + srcIdxs);
                                                    }
                                                }

                                                int printed = 0;
                                                for (Integer srcIdx : sourceInsnsToPrint) {
                                                    if (srcIdx == null) {
                                                        continue;
                                                    }
                                                    if (printed++ >= 12) {
                                                        out.println("      (additional source windows omitted)");
                                                        break;
                                                    }
                                                    out.println("    --- source instruction window: [" + srcIdx + "] ---");
                                                    int sFrom = Math.max(0, srcIdx - 20);
                                                    int sTo = Math.min(mn.instructions.size() - 1, srcIdx + 20);
                                                    for (int i = sFrom; i <= sTo; i++) {
                                                        org.objectweb.asm.tree.AbstractInsnNode n = mn.instructions.get(i);
                                                        if (n instanceof org.objectweb.asm.tree.JumpInsnNode pj) {
                                                            int sTarget = mn.instructions.indexOf(pj.label);
                                                            out.println("    [" + i + "] " + insnToString(n) + " -> [" + sTarget + "]");
                                                        } else {
                                                            out.println("    [" + i + "] " + insnToString(n));
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } catch (Throwable t) {
                                    out.println("  <frame dump failed: " + t + ">");
                                }

                                for (Integer p : predecessors) {
                                    out.println("  --- predecessor window: [" + p + "] -> [" + target + "] ---");
                                    int pFrom = Math.max(0, p - 6);
                                    int pTo = Math.min(mn.instructions.size() - 1, p + 6);
                                    for (int i = pFrom; i <= pTo; i++) {
                                        org.objectweb.asm.tree.AbstractInsnNode n = mn.instructions.get(i);
                                        if (n instanceof org.objectweb.asm.tree.JumpInsnNode pj) {
                                            int pTarget = mn.instructions.indexOf(pj.label);
                                            out.println("  [" + i + "] " + insnToString(n) + " -> [" + pTarget + "]");
                                        } else {
                                            out.println("  [" + i + "] " + insnToString(n));
                                        }
                                    }
                                }
                            }
                        }
                    }
                    ae.printStackTrace(out);
                    return;
                }
            }
        } catch (Throwable t) {
            t.printStackTrace(out);
        }
    }

    /**
     * Generates a descriptor string based on the prefix of a Perl variable name.
     *
     * @param varName The Perl variable name, which typically starts with a special character
     *                indicating its type (e.g., '%', '@', or '$').
     * @return A descriptor string representing the type of the Perl variable.
     */
    public static String getVariableDescriptor(String varName) {
        // Handle null or empty variable names (gaps in symbol table)
        // These represent unused slots in the local variable array
        if (varName == null || varName.isEmpty()) {
            return "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;";
        }

        // Extract the first character of the variable name
        char firstChar = varName.charAt(0);

        // Use a switch statement to determine the descriptor based on the first character
        return switch (firstChar) {
            case '%' -> "Lorg/perlonjava/runtime/runtimetypes/RuntimeHash;";
            case '@' -> "Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;";
            default -> "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;";
        };
    }

    /**
     * Generates a class name based on the prefix of a Perl variable name.
     *
     * @param varName The Perl variable name, which typically starts with a special character
     *                indicating its type (e.g., '%', '@', or '$').
     * @return A class name string representing the type of the Perl variable.
     */
    public static String getVariableClassName(String varName) {
        // Handle null or empty variable names (gaps in symbol table)
        // These represent unused slots in the local variable array
        if (varName == null || varName.isEmpty()) {
            return "org/perlonjava/runtime/runtimetypes/RuntimeScalar";
        }

        // Extract the first character of the variable name
        char firstChar = varName.charAt(0);

        // Use a switch statement to determine the class name based on the first character
        return switch (firstChar) {
            case '%' -> "org/perlonjava/runtime/runtimetypes/RuntimeHash";
            case '@' -> "org/perlonjava/runtime/runtimetypes/RuntimeArray";
            default -> "org/perlonjava/runtime/runtimetypes/RuntimeScalar";
        };
    }

    /**
     * Creates a new class with a method based on the provided context, environment, and abstract
     * syntax tree (AST).
     *
     * @param ctx         The emitter context containing information for code generation.
     * @param ast         The abstract syntax tree representing the method body.
     * @param useTryCatch Flag to enable try-catch in the generated class. This is used in `eval` operator.
     * @return The generated class.
     */
    public static Class<?> createClassWithMethod(EmitterContext ctx, Node ast, boolean useTryCatch) {
        byte[] classData = getBytecode(ctx, ast, useTryCatch);
        return loadBytecode(ctx, classData);
    }

    public static byte[] getBytecode(EmitterContext ctx, Node ast, boolean useTryCatch) {
        boolean asmDebug = System.getenv("JPERL_ASM_DEBUG") != null;

        try {
            return getBytecodeInternal(ctx, ast, useTryCatch, false);
        } catch (MethodTooLargeException tooLarge) {
            discardPendingFormatExpressions(ctx);
            throw tooLarge;
        } catch (InterpreterFallbackException fallback) {
            discardPendingFormatExpressions(ctx);
            discardUninstalledDirectCallDescriptors(ctx);
            // Re-throw - caller will handle interpreter fallback
            throw fallback;
        } catch (ArrayIndexOutOfBoundsException frameComputeCrash) {
            discardPendingFormatExpressions(ctx);
            if (!USE_INTERPRETER_FALLBACK) {
                discardUninstalledDirectCallDescriptors(ctx);
                throw frameComputeCrash;
            }
            // ASM frame computation failed - fall back to interpreter
            // This commonly happens with nested defers and complex control flow
            
            boolean showFallback = System.getenv("JPERL_SHOW_FALLBACK") != null;
            if (showFallback || asmDebug) {
                frameComputeCrash.printStackTrace();
                try {
                    String failingClass = (ctx != null && ctx.javaClassInfo != null)
                            ? ctx.javaClassInfo.javaClassName
                            : "<unknown>";
                    int failingIndex = ast != null ? ast.getIndex() : -1;
                    String fileName = (ctx != null && ctx.errorUtil != null) ? ctx.errorUtil.getFileName() : "<unknown>";
                    int lineNumber = -1;
                    if (ctx != null && ctx.errorUtil != null && failingIndex >= 0) {
                        ctx.errorUtil.setTokenIndex(-1);
                        ctx.errorUtil.setLineNumber(1);
                        lineNumber = ctx.errorUtil.getLineNumber(failingIndex);
                    }
                    String at = lineNumber >= 0 ? (fileName + ":" + lineNumber) : fileName;
                    System.err.println("ASM frame compute crash in generated class: " + failingClass + 
                            " (astIndex=" + failingIndex + ", at " + at + ") - using interpreter fallback");
                } catch (Throwable ignored) {
                }
            }
            
            if (asmDebug) {
                try {
                    // Reset JavaClassInfo to avoid reusing partially-resolved Labels.
                    if (ctx != null && ctx.javaClassInfo != null) {
                        String previousName = ctx.javaClassInfo.javaClassName;
                        ctx.javaClassInfo = new JavaClassInfo();
                        ctx.javaClassInfo.javaClassName = previousName;
                        ctx.clearContextCache();
                    }
                    getBytecodeInternal(ctx, ast, useTryCatch, true);
                } catch (Throwable diagErr) {
                    diagErr.printStackTrace();
                }
            }
            
            // Compile to interpreter as fallback
            InterpretedCode interpretedCode = compileToInterpreter(ast, ctx, useTryCatch);
            discardUninstalledDirectCallDescriptors(ctx);
            String[] envNames = ctx.capturedEnv != null ? ctx.capturedEnv : ctx.symbolTable.getVariableNames();
            throw new InterpreterFallbackException(interpretedCode, envNames, frameComputeCrash);
        } catch (PerlCompilerException compileError) {
            discardPendingFormatExpressions(ctx);
            if (asmDebug && causedByAsmFrameMerge(compileError)) {
                compileError.printStackTrace();
                try {
                    if (ctx != null && ctx.javaClassInfo != null) {
                        String previousName = ctx.javaClassInfo.javaClassName;
                        ctx.javaClassInfo = new JavaClassInfo();
                        ctx.javaClassInfo.javaClassName = previousName;
                        ctx.clearContextCache();
                    }
                    getBytecodeInternal(ctx, ast, useTryCatch, true);
                } catch (Throwable diagErr) {
                    diagErr.printStackTrace();
                }
            }
            throw compileError;
        } catch (RuntimeException compileError) {
            discardPendingFormatExpressions(ctx);
            throw compileError;
        }
    }

    private static void discardPendingFormatExpressions(EmitterContext ctx) {
        if (ctx != null && ctx.javaClassInfo != null
                && ctx.javaClassInfo.javaClassName != null) {
            RuntimeFormatExpressionRegistry.discardClass(
                    ctx.javaClassInfo.javaClassName);
        }
    }

    /** Release direct-call owners created by JVM generation that did not install an optree. */
    public static void discardUninstalledDirectCallDescriptors(EmitterContext ctx) {
        if (ctx == null || ctx.javaClassInfo == null) return;
        JavaClassInfo info = ctx.javaClassInfo;
        if (info.padConstants != null) {
            RuntimeCode.discardUninstalledCompiledDirectCallDescriptors(
                    info.padConstants.toArray(new RuntimeBase[0]));
        }
        info.embeddedPadConstants.values().forEach(
                RuntimeCode::discardUninstalledCompiledDirectCallDescriptors);
    }

    private static boolean causedByAsmFrameMerge(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            for (StackTraceElement frame : cause.getStackTrace()) {
                if (frame.getClassName().equals("org.objectweb.asm.Frame")
                        && frame.getMethodName().equals("merge")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static byte[] getBytecodeInternal(EmitterContext ctx, Node ast, boolean useTryCatch, boolean disableFrames) {
        String className = ctx.javaClassInfo.javaClassName;
        ctx.javaClassInfo.pristineArgsSnapshotRequired =
                org.perlonjava.frontend.analysis.PristineArgsSnapshotAnalysis
                        .requiresSnapshot(ast,
                                (String) ast.getAnnotation("compiledSubroutineName"));
        ctx.javaClassInfo.readOnlyArgumentCandidate =
                org.perlonjava.frontend.analysis.ReadOnlyArgumentUnpackAnalysis.analyze(ast);
        org.perlonjava.frontend.analysis.LexicalDeclarationDominanceAnalysis.annotate(ast,
                ctx.javaClassInfo.readOnlyArgumentCandidate == null
                        ? null : ctx.javaClassInfo.readOnlyArgumentCandidate.assignment());
        if (Boolean.TRUE.equals(ast.getAnnotation("blockIsSubroutine"))) {
            ctx.javaClassInfo.integerOnlyLexicalNames =
                    org.perlonjava.frontend.analysis.IntegerOnlyLexicalAnalysis.annotate(ast);
        }
        ctx.javaClassInfo.lexicalDominanceRoot = ast;
        String[] stableHashMutationMethodKeys =
                ctx.javaClassInfo.readOnlyArgumentCandidate != null
                        && ctx.javaClassInfo.readOnlyArgumentCandidate.stableHashFieldCells()
                ? ctx.javaClassInfo.readOnlyArgumentCandidate.hashKeys().toArray(String[]::new)
                : null;
        ctx.javaClassInfo.skipRegexStateSnapshot =
                org.perlonjava.frontend.analysis.RegexStateSnapshotAnalysis.canSkipSnapshot(ast);
        ctx.javaClassInfo.freshArithmeticReturn =
                Boolean.TRUE.equals(ast.getAnnotation("blockIsSubroutine"))
                        && org.perlonjava.frontend.analysis.RegexStateSnapshotAnalysis
                                .hasFreshArithmeticReturn(ast);
        ctx.javaClassInfo.readOnlyArgumentFlagSlot = -1;
        ctx.javaClassInfo.readOnlyArgumentSlots = java.util.Collections.emptyMap();
        ctx.javaClassInfo.readOnlyArgumentHashFieldSlots = java.util.Collections.emptyMap();
        ctx.javaClassInfo.readOnlyArgumentArrayFieldSlots = java.util.Collections.emptyMap();
        ctx.javaClassInfo.readOnlyArgumentFreshScalarReturn =
                ctx.javaClassInfo.readOnlyArgumentCandidate != null
                        && ctx.javaClassInfo.readOnlyArgumentCandidate.freshScalarReturn();
        ctx.javaClassInfo.emittingReadOnlyArgumentFallback = false;
        String methodName = "apply";
        byte[] classData = null;
        boolean asmDebug = System.getenv("JPERL_ASM_DEBUG") != null;
        String asmDebugClassFilter = System.getenv("JPERL_ASM_DEBUG_CLASS");
        boolean asmDebugClassMatches = asmDebugClassFilter == null
                || asmDebugClassFilter.isEmpty()
                || className.contains(asmDebugClassFilter)
                || className.replace('/', '.').contains(asmDebugClassFilter);

        try {
            // Use capturedEnv if available (for eval), otherwise get from symbol table
            String[] env = (ctx.capturedEnv != null) ? ctx.capturedEnv : ctx.symbolTable.getVariableNames();

            // Create a ClassWriter with COMPUTE_FRAMES for automatic frame computation
            // Only disable for explicit diagnostic pass
            int cwFlags = disableFrames
                    ? ClassWriter.COMPUTE_MAXS
                    : (ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            ClassWriter cw = new ClassWriter(cwFlags);
            ctx.cw = cw;

            // The context type is determined by the caller.
            ctx.contextType = RuntimeContextType.RUNTIME;

            ByteCodeSourceMapper.setDebugInfoFileName(ctx);

            // Define the class with version, access flags, name, signature, superclass, and interfaces
            // Implement PerlSubroutine interface for direct method calls (no MethodHandle conversion needed)
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, className, null, "java/lang/Object",
                    new String[]{"org/perlonjava/runtime/runtimetypes/CloneablePerlSubroutine"});
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Create class: " + className);

            // Add instance fields to the class for closure variables
            for (String fieldName : env) {
                // Skip null entries (gaps in sparse symbol table)
                if (fieldName == null || fieldName.isEmpty()) {
                    continue;
                }
                String descriptor = getVariableDescriptor(fieldName);
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Create instance field: " + descriptor);
                cw.visitField(Opcodes.ACC_PUBLIC, fieldName, descriptor, null, null).visitEnd();
            }

            // Add instance field for __SUB__ code reference
            cw.visitField(Opcodes.ACC_PUBLIC, "__SUB__", "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", null, null).visitEnd();

            // Pre-apply CompilerFlagNodes to capture effective warning flags
            // This ensures that 'use warnings FATAL => "all"' affects WARNING_BITS
            applyCompilerFlagNodes(ctx, ast);

            // Add static field WARNING_BITS for per-closure warning state (caller()[9] support)
            String warningBits = ctx.symbolTable.getWarningBitsString();
            cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                    "WARNING_BITS", "Ljava/lang/String;", null, warningBits).visitEnd();

            // Add a constructor with parameters for initializing the fields
            // Include ALL env slots (even nulls) so signature matches caller expectations
            StringBuilder constructorDescriptor = new StringBuilder("(");
            for (int i = skipVariables; i < env.length; i++) {
                String descriptor = getVariableDescriptor(env[i]);  // handles nulls gracefully
                constructorDescriptor.append(descriptor);
            }
            constructorDescriptor.append(")V");
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("constructorDescriptor: " + constructorDescriptor);
            ctx.mv =
                    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", constructorDescriptor.toString(), null, null);
            MethodVisitor mv = ctx.mv;
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0); // Load 'this'
            mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    "java/lang/Object",
                    "<init>",
                    "()V",
                    false); // Call the superclass constructor
            for (int i = skipVariables; i < env.length; i++) {
                // Skip null entries (gaps in sparse symbol table)
                if (env[i] == null || env[i].isEmpty()) {
                    continue;
                }
                String descriptor = getVariableDescriptor(env[i]);

                mv.visitVarInsn(Opcodes.ALOAD, 0); // Load 'this'
                mv.visitVarInsn(Opcodes.ALOAD, i - 2); // Load the constructor argument
                mv.visitFieldInsn(
                        Opcodes.PUTFIELD, ctx.javaClassInfo.javaClassName, env[i], descriptor); // Set the instance field
            }
            mv.visitInsn(Opcodes.RETURN); // Return void
            mv.visitMaxs(0, 0); // Automatically computed
            mv.visitEnd();

            emitClosureCloneMetadata(cw, className, env, constructorDescriptor.toString());

            // Create the public "apply" method for the generated class
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Create the method");
            // Buffer the method so unused slot numbers can be reused before ASM
            // computes frames; see LocalSlotCoalescer.
            final org.objectweb.asm.tree.MethodNode applyNode = new org.objectweb.asm.tree.MethodNode(
                    Opcodes.ASM9,
                    Opcodes.ACC_PUBLIC,
                    "apply",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeArray;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    null,
                    new String[]{"java/lang/Exception"});
            ctx.mv = applyNode;
            mv = ctx.mv;

            // Generate the subroutine block
            mv.visitCode();

            // Initialize local variables with closure values from instance fields
            // Skip some indices because they are reserved for special arguments (this, "@_" and call
            // context)
            for (int i = skipVariables; i < env.length; i++) {
                // Skip null entries (gaps in sparse array)
                if (env[i] == null) {
                    mv.visitInsn(Opcodes.ACONST_NULL);
                    mv.visitVarInsn(Opcodes.ASTORE, i);
                    continue;
                }
                String descriptor = getVariableDescriptor(env[i]);
                mv.visitVarInsn(Opcodes.ALOAD, 0); // Load 'this'
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Init closure variable: " + descriptor);
                mv.visitFieldInsn(Opcodes.GETFIELD, ctx.javaClassInfo.javaClassName, env[i], descriptor);
                mv.visitVarInsn(Opcodes.ASTORE, i);
            }

            // IMPORTANT (JVM verifier): captured/lexical variables may live in *sparse* local slots,
            // because their indices come from the symbol table (pad) and can include gaps. A
            // closure's capturedEnv contains only captured variables, while the symbol table also
            // contains locals declared in the closure. Reserve through the complete lexical pad,
            // or temporaries can overlap locals and local declarations can read uninitialized
            // slots. The latter produces VerifyError: Bad local variable type.
            //
            // During bytecode emission we also allocate temporary locals via
            // ctx.symbolTable.allocateLocalVariable(). If that allocator's current index is still
            // below env.length, temporaries could be assigned into slots that are reserved for
            // captured variables (even if those slots are currently "null" gaps in env[]), or into
            // slots that will be accessed later as references.
            //
            // That overlap can produce invalid stack frames such as: locals[n] == TOP at an ALOAD,
            // which the JVM rejects with VerifyError: Bad local variable type.
            //
            // Ensure temporaries start *after* the complete lexical variable range.
            //
            // NOTE: ctx.symbolTable.allocateLocalVariable() mutates the symbol table's internal
            // index counter. In eval-string compilation we may reuse the captured symbol table
            // instance across many eval invocations. If we don't reset the counter for each
            // generated method, the local slot numbers will grow without bound (eventually
            // producing invalid stack map frames / VerifyError).
            TempLocalCountVisitor tempCountVisitor = new TempLocalCountVisitor();
            ast.accept(tempCountVisitor);
            java.util.List<org.perlonjava.frontend.astnode.OperatorNode> lexicalDeclarations =
                    new java.util.ArrayList<>(tempCountVisitor.getLexicalDeclarations());
            int lexicalPadLength;
            if (ctx.sourceLexicalSlotMap != null) {
                // Captured variables may be compacted into env while body
                // declarations retain parser pad slots. Assign declarations
                // after the complete existing lexical range and extend the
                // source map for references that were bound before emission.
                int nextSlot = Math.max(env.length,
                        ctx.symbolTable.getVariableNames().length);
                lexicalDeclarations.sort(java.util.Comparator.comparingInt(declaration ->
                        (Integer) declaration.getAnnotation("lexicalPadSlot")));
                for (org.perlonjava.frontend.astnode.OperatorNode declaration
                        : lexicalDeclarations) {
                    if (declaration.getAnnotation("lexicalPadSlot") instanceof Integer sourceSlot) {
                        declaration.setAnnotation("emittedJvmLexicalSlot", nextSlot);
                        ctx.sourceLexicalSlotMap.put(sourceSlot, nextSlot++);
                    }
                }
                lexicalPadLength = nextSlot;
            } else {
                lexicalPadLength = Math.max(env.length,
                        ctx.symbolTable.getVariableNames().length);
            }
            ctx.symbolTable.resetLocalVariableIndex(lexicalPadLength);

            // Pre-initialize temporary local slots to avoid VerifyError
            // Temporaries are allocated dynamically during bytecode emission via
            // ctx.symbolTable.allocateLocalVariable(). We pre-initialize slots to ensure
            // they're not in TOP state when accessed. Use a visitor to estimate the
            // actual number needed based on AST structure rather than a fixed count.
            for (org.perlonjava.frontend.astnode.OperatorNode declaration : lexicalDeclarations) {
                Integer slot = declaration.getAnnotation("emittedJvmLexicalSlot") instanceof Integer emitted
                        ? emitted
                        : declaration.getAnnotation("sourceOrderLexicalSlot") instanceof Integer source
                                ? source : null;
                if (slot != null) {
                    mv.visitInsn(Opcodes.ACONST_NULL);
                    mv.visitVarInsn(Opcodes.ASTORE, slot);
                }
            }

            // Pre-initialize temporary slots after the complete lexical pad.
            int preInitTempLocalsStart = lexicalPadLength;
            int preInitTempLocalsCount = tempCountVisitor.getMaxTempCount()
                    + TempLocalCountVisitor.LOCAL_SLOT_SAFETY_MARGIN;
            // The estimate above can undercount, and a slot read before its first
            // store fails verification. Initialize the estimated range here and
            // emit the exact remainder in a block at the end of the method, once
            // the allocator's high-water mark is known.
            for (int i = preInitTempLocalsStart; i < preInitTempLocalsStart + preInitTempLocalsCount; i++) {
                mv.visitInsn(Opcodes.ACONST_NULL);
                mv.visitVarInsn(Opcodes.ASTORE, i);
            }
            final int preInitTempLocalsEstimatedEnd = preInitTempLocalsStart + preInitTempLocalsCount;
            final Label deferredSlotInit = new Label();
            final Label bodyStartAfterSlotInit = new Label();
            mv.visitJumpInsn(Opcodes.GOTO, deferredSlotInit);
            mv.visitLabel(bodyStartAfterSlotInit);

            // Determine whether this sub needs full scope-exit cleanup emission
            // or can use a minimal null-store fast path. See CleanupNeededVisitor
            // and JavaClassInfo.cleanupNeeded. JPERL_FORCE_CLEANUP=1 bypasses the
            // analysis (forces cleanupNeeded=true) as an escape hatch.
            ctx.javaClassInfo.isLvalueSubroutine =
                    Boolean.TRUE.equals(ast.getAnnotation("subroutineIsLvalue"));
            ctx.isLvalueSubroutine = ctx.javaClassInfo.isLvalueSubroutine;
            if (FORCE_CLEANUP) {
                ctx.javaClassInfo.cleanupNeeded = true;
            } else {
                org.perlonjava.frontend.analysis.CleanupNeededVisitor cleanupVisitor =
                        new org.perlonjava.frontend.analysis.CleanupNeededVisitor();
                ast.accept(cleanupVisitor);
                // A try-expression wrapper can leave via PerlNonLocalReturnException
                // after its finally block. Its locals need cleanup-stack registrations
                // even when ordinary AST analysis sees no user calls or blesses.
                ctx.javaClassInfo.cleanupNeeded = ctx.javaClassInfo.isTryExpressionWrapper
                        || cleanupVisitor.needsCleanup();
            }

            // Manual frames removed - using COMPUTE_FRAMES for automatic frame computation

            // Allocate slots for tail call trampoline (codeRef and args)
            // These are used at returnLabel for TAILCALL handling
            int tailCallCodeRefSlot = ctx.symbolTable.allocateLocalVariable();
            int tailCallArgsSlot = ctx.symbolTable.allocateLocalVariable();
            ctx.javaClassInfo.tailCallCodeRefSlot = tailCallCodeRefSlot;
            ctx.javaClassInfo.tailCallArgsSlot = tailCallArgsSlot;
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, tailCallCodeRefSlot);
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, tailCallArgsSlot);

            // Allocate slot for control flow check temp storage
            // This is used at call sites to temporarily store marked RuntimeControlFlowList
            int controlFlowTempSlot = ctx.symbolTable.allocateLocalVariable();
            ctx.javaClassInfo.controlFlowTempSlot = controlFlowTempSlot;
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, controlFlowTempSlot);

            int controlFlowActionSlot = ctx.symbolTable.allocateLocalVariable();
            ctx.javaClassInfo.controlFlowActionSlot = controlFlowActionSlot;
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ISTORE, controlFlowActionSlot);

            int spillSlotCount = System.getenv("JPERL_SPILL_SLOTS") != null
                    ? Integer.parseInt(System.getenv("JPERL_SPILL_SLOTS"))
                    : 16;
            ctx.javaClassInfo.spillSlots = new int[spillSlotCount];
            ctx.javaClassInfo.spillTop = 0;
            for (int i = 0; i < spillSlotCount; i++) {
                int slot = ctx.symbolTable.allocateLocalVariable();
                ctx.javaClassInfo.spillSlots[i] = slot;
                mv.visitInsn(Opcodes.ACONST_NULL);
                mv.visitVarInsn(Opcodes.ASTORE, slot);
            }

            // Direct JVM-to-JVM calls bypass RuntimeCode.apply(), so retain
            // generated-frame metadata for dynamic wrappers such as
            // &{"CORE::__SUB__"}. Capture the execution state once so frame
            // teardown does not perform a second thread-local runtime lookup.
            int jvmFrameStateSlot = ctx.symbolTable.allocateLocalVariable();
            ctx.javaClassInfo.jvmFrameStateSlot = jvmFrameStateSlot;
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/PerlRuntime",
                    "current",
                    "()Lorg/perlonjava/runtime/runtimetypes/PerlRuntime;", false);
            mv.visitFieldInsn(Opcodes.GETFIELD,
                    "org/perlonjava/runtime/runtimetypes/PerlRuntime",
                    "executionState",
                    "Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;");
            mv.visitVarInsn(Opcodes.ASTORE, jvmFrameStateSlot);
            mv.visitVarInsn(Opcodes.ALOAD, jvmFrameStateSlot);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, ctx.javaClassInfo.javaClassName,
                    "__SUB__", "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");
            mv.visitInsn(ctx.javaClassInfo.isSortComparator ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "pushJvmFrame",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;Z)V",
                    false);

            // Create a label for the return point
            ctx.javaClassInfo.returnLabel = new Label();

            // The control-flow emitter must not resolve a switch-only
            // continue/break in eval BLOCK code against a topicalizer from
            // its caller.  useTryCatch is precisely the eval-BLOCK method
            // boundary; retain that fact in the class metadata while emitting
            // its AST so the marker reaches the eval catcher.
            ctx.javaClassInfo.isInEvalBlock = useTryCatch;

            // Prepare to visit the AST to generate bytecode
            EmitterVisitor visitor = new EmitterVisitor(ctx);

            // Setup local variables and environment for the method
            int dynamicIndex = Local.localSetup(ctx, ast, mv);
            // Store dynamicIndex so goto &sub can access it for cleanup before tail call
            ctx.javaClassInfo.dynamicLevelSlot = dynamicIndex;

            if (!ctx.javaClassInfo.skipRegexStateSnapshot) {
                mv.visitVarInsn(Opcodes.ALOAD, jvmFrameStateSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RegexState", "save",
                        "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)V", false);
            }

            // Store the computed RuntimeList return value in a dedicated local slot.
            // This keeps the operand stack empty at join labels (endCatch), avoiding
            // inconsistent stack map frames when multiple control-flow paths merge.
            int returnListSlot = ctx.symbolTable.allocateLocalVariable();

            // Spill the raw RuntimeBase return value for stack-neutral joins at returnLabel.
            // Any path that jumps to returnLabel must arrive with an empty operand stack.
            int returnValueSlot = ctx.symbolTable.allocateLocalVariable();
            ctx.javaClassInfo.returnValueSlot = returnValueSlot;
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, returnValueSlot);

            // Slot to save eval error across DVM teardown (used only when useTryCatch=true)
            int evalErrorSlot = -1;

            // Labels for eval-block try/catch wrapping (used only when useTryCatch=true)
            Label tryStart = null;
            Label tryEnd = null;
            Label catchBlock = null;
            Label endCatch = null;

            // Recorded my-variable local indices for eval exception cleanup.
            // Populated during ast.accept(visitor) when useTryCatch is true.
            java.util.List<Integer> evalCleanupLocals = null;
            java.util.Map<Integer, String> evalCleanupScalarNames = null;
            int evalArgumentDepthSlot = -1;
            int evalMethodInvocantDepthSlot = -1;
            int evalMortalMarkDepthSlot = -1;
            int evalTemporaryRootDepthSlot = -1;
            int evalForeachSourceOwnerDepthSlot = -1;
            int evalJvmFrameDepthSlot = -1;
            int evalThrowableSlot = -1;

            if (useTryCatch) {
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("useTryCatch");

                // --------------------------------
                // Start of try-catch block
                // --------------------------------

                evalErrorSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitInsn(Opcodes.ACONST_NULL);
                mv.visitVarInsn(Opcodes.ASTORE, evalErrorSlot);

                // Record runtime-owned call frames before the protected eval
                // body starts. The catch path finishes only staged arguments
                // and chained invocant holds created inside this boundary.
                evalArgumentDepthSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "callArgumentFrameDepth",
                        "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)I", false);
                mv.visitVarInsn(Opcodes.ISTORE, evalArgumentDepthSlot);

                evalMethodInvocantDepthSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "methodInvocantHoldDepth",
                        "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)I", false);
                mv.visitVarInsn(Opcodes.ISTORE, evalMethodInvocantDepthSlot);

                evalMortalMarkDepthSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "markDepth", "()I", false);
                mv.visitVarInsn(Opcodes.ISTORE, evalMortalMarkDepthSlot);
                evalTemporaryRootDepthSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "temporaryRootDepth", "()I", false);
                mv.visitVarInsn(Opcodes.ISTORE, evalTemporaryRootDepthSlot);
                evalForeachSourceOwnerDepthSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "foreachSourceOwnerDepth", "()I", false);
                mv.visitVarInsn(Opcodes.ISTORE, evalForeachSourceOwnerDepthSlot);
                evalJvmFrameDepthSlot = ctx.symbolTable.allocateLocalVariable();
                mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "jvmFrameDepth",
                        "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;)I", false);
                mv.visitVarInsn(Opcodes.ISTORE, evalJvmFrameDepthSlot);
                evalThrowableSlot = ctx.symbolTable.allocateLocalVariable();

                tryStart = new Label();
                tryEnd = new Label();
                catchBlock = new Label();
                endCatch = new Label();

                // Define the try-catch block before visiting body labels.
                mv.visitTryCatchBlock(tryStart, tryEnd, catchBlock, "java/lang/Throwable");

                mv.visitLabel(tryStart);
                // --------------------------------
                // Start of the try block
                // --------------------------------

                // Track eval depth for $^S: RuntimeCode.evalDepth++
                emitEvalDepthIncrement(mv);

                // Set $@ to an empty string if no exception occurs
                mv.visitLdcInsn("main::@");
                mv.visitLdcInsn("");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                        "setGlobalVariable",
                        "(Ljava/lang/String;Ljava/lang/String;)V", false);

                // Record the first user-code local variable index.
                // Locals from this index onward are Perl my-variables and temporaries
                // allocated during eval body compilation. These need scope-exit cleanup
                // when die unwinds through the eval (exception handler).
                // Enable recording of my-variable indices for eval exception cleanup.
                ctx.javaClassInfo.evalCleanupLocals = new java.util.ArrayList<>();
                ctx.javaClassInfo.evalCleanupScalarNames = new java.util.HashMap<>();

                ast.accept(visitor);

                // Snapshot and disable recording of my-variable indices.
                evalCleanupLocals = ctx.javaClassInfo.evalCleanupLocals;
                evalCleanupScalarNames = ctx.javaClassInfo.evalCleanupScalarNames;
                ctx.javaClassInfo.evalCleanupLocals = null;
                ctx.javaClassInfo.evalCleanupScalarNames = null;

                // Normal fallthrough return: spill and jump with empty operand stack.
                mv.visitVarInsn(Opcodes.ASTORE, returnValueSlot);
                mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);

                // Handle the return value
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Return the last value");


                // --------------------------------
                // End of the try block
                // --------------------------------
                // NOTE: We intentionally delay tryEnd/endCatch labels until after the
                // return-value materialization and trampoline checks below.
                // This ensures eval BLOCK catches control-flow marker errors raised
                // during epilogue processing (e.g. bad goto), instead of escaping and
                // terminating top-level execution.

                // --------------------------------
                // End of try-catch block is emitted AFTER the epilogue/trampoline.
                // --------------------------------
            } else {
                // No eval try-catch block is used. A subroutine that skips
                // MyVarCleanupStack registration still needs its lexicals
                // retired when an operator throws, so record them and cover
                // the body with a handler that costs nothing on normal exit.
                boolean retireUnregisteredLexicals =
                        Boolean.TRUE.equals(ast.getAnnotation("blockIsSubroutine"))
                        && !ctx.javaClassInfo.cleanupNeeded;
                Label bodyStart = null;
                if (retireUnregisteredLexicals) {
                    ctx.javaClassInfo.evalCleanupLocals = new java.util.ArrayList<>();
                    ctx.javaClassInfo.evalCleanupScalarNames = new java.util.HashMap<>();
                    bodyStart = new Label();
                    mv.visitLabel(bodyStart);
                }

                ast.accept(visitor);

                // Normal fallthrough return: spill and jump with empty operand stack.
                mv.visitVarInsn(Opcodes.ASTORE, returnValueSlot);
                mv.visitJumpInsn(Opcodes.GOTO, ctx.javaClassInfo.returnLabel);

                if (retireUnregisteredLexicals) {
                    java.util.List<Integer> bodyLocals = new java.util.ArrayList<>(
                            new java.util.LinkedHashSet<>(ctx.javaClassInfo.evalCleanupLocals));
                    java.util.Map<Integer, String> bodyScalarNames =
                            ctx.javaClassInfo.evalCleanupScalarNames;
                    ctx.javaClassInfo.evalCleanupLocals = null;
                    ctx.javaClassInfo.evalCleanupScalarNames = null;
                    if (!bodyLocals.isEmpty()) {
                        Label bodyEnd = new Label();
                        Label bodyHandler = new Label();
                        mv.visitLabel(bodyEnd);
                        mv.visitLabel(bodyHandler);
                        // Stack: [Throwable]
                        mv.visitLdcInsn(bodyLocals.size());
                        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                        for (int i = 0; i < bodyLocals.size(); i++) {
                            mv.visitInsn(Opcodes.DUP);
                            mv.visitLdcInsn(i);
                            mv.visitVarInsn(Opcodes.ALOAD, bodyLocals.get(i));
                            mv.visitInsn(Opcodes.AASTORE);
                        }
                        mv.visitLdcInsn(bodyLocals.size());
                        mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
                        for (int i = 0; i < bodyLocals.size(); i++) {
                            String name = bodyScalarNames.get(bodyLocals.get(i));
                            if (name == null) continue;
                            mv.visitInsn(Opcodes.DUP);
                            mv.visitLdcInsn(i);
                            mv.visitLdcInsn(name);
                            mv.visitInsn(Opcodes.AASTORE);
                        }
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                                "retireUnregisteredLexicalsOnThrow",
                                "(Ljava/lang/Throwable;[Ljava/lang/Object;[Ljava/lang/String;)Ljava/lang/Throwable;",
                                false);
                        mv.visitInsn(Opcodes.ATHROW);
                        // Registered after the body so handlers emitted inside
                        // it precede this one in the exception table.
                        mv.visitTryCatchBlock(bodyStart, bodyEnd, bodyHandler,
                                "java/lang/Throwable");
                    }
                }

                // Handle the return value
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Return the last value");
            }

            // Join point for all returns/gotos. Must be stack-neutral.
            mv.visitLabel(ctx.javaClassInfo.returnLabel);
            mv.visitVarInsn(Opcodes.ALOAD, returnValueSlot);

            // Transform the value in the stack to RuntimeList BEFORE local teardown.
            // Materialize it into a local slot immediately so all subsequent control-flow
            // checks operate from locals and join points don't depend on operand stack shape.
            mv.visitVarInsn(Opcodes.ILOAD, 2);
            mv.visitInsn(ctx.javaClassInfo.isLvalueSubroutine ? Opcodes.ICONST_0 : Opcodes.ICONST_1);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "returnList",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;IZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                    false);
            mv.visitVarInsn(Opcodes.ASTORE, returnListSlot);
            if (ctx.javaClassInfo.freshArithmeticReturn
                    && !ctx.javaClassInfo.isLvalueSubroutine) {
                mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "markFreshNumericResult",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;)V",
                        false);
            }
            if (ctx.javaClassInfo.readOnlyArgumentFreshScalarReturn
                    && ctx.javaClassInfo.readOnlyArgumentFlagSlot >= 0) {
                Label ordinaryReturn = new Label();
                mv.visitVarInsn(Opcodes.ILOAD,
                        ctx.javaClassInfo.readOnlyArgumentFlagSlot);
                mv.visitJumpInsn(Opcodes.IFEQ, ordinaryReturn);
                mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitFieldInsn(Opcodes.PUTFIELD,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "freshScalarResult", "Z");
                mv.visitLabel(ordinaryReturn);
            }

            // (Return-path cleanup is emitted at each 'return' site in handleReturnOperator.)

            // Check for non-local control flow markers (LAST/NEXT/REDO/GOTO).
            // TAILCALL is now handled at call sites, so we only see non-TAILCALL markers here.
            // For eval blocks, these are errors. For normal subs, we just propagate (return with marker).
            if (ENABLE_TAILCALL_TRAMPOLINE) {
                Label normalReturn = new Label();

                mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeList",
                        "isNonLocalGoto",
                        "()Z",
                        false);
                mv.visitJumpInsn(Opcodes.IFEQ, normalReturn);  // Not marked, return normally

                // Marked with non-TAILCALL marker (LAST/NEXT/REDO/GOTO/RETURN)
                // A compiled named/anonymous sub bypasses RuntimeCode.apply()
                // when the emitter can invoke its PerlSubroutine directly, so
                // enforce the escaping-loop-control boundary here as well.
                // Eval blocks intentionally defer this to their caller.
                if (!useTryCatch) {
                    mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                    mv.visitInsn(Boolean.TRUE.equals(ast.getAnnotation("generatedClassConstructor"))
                            ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    mv.visitInsn(Boolean.TRUE.equals(ast.getAnnotation("classAdjustBlock"))
                            ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                            "handleEscapingLoopControl",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;ZZ)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;",
                            false);
                    mv.visitVarInsn(Opcodes.ASTORE, returnListSlot);
                }
                if (useTryCatch) {
                    // For eval BLOCK: RETURN markers should propagate (not error),
                    // because 'return' inside map/grep inside eval should exit the enclosing sub.
                    mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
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
                    int evalControlFlowTypeSlot = ctx.symbolTable.allocateLocalVariable();
                    mv.visitVarInsn(Opcodes.ISTORE, evalControlFlowTypeSlot);
                    // `continue` and `break` are switch-only controls. Their
                    // normalized NEXT/LAST markers must be caught by eval even
                    // though ordinary next/last may target an enclosing loop.
                    Label ordinaryLoopControl = new Label();
                    mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                    mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                            "isSwitchControl", "()Z", false);
                    mv.visitJumpInsn(Opcodes.IFEQ, ordinaryLoopControl);
                    Label evalBoundaryError = new Label();
                    mv.visitJumpInsn(Opcodes.GOTO, evalBoundaryError);
                    mv.visitLabel(ordinaryLoopControl);
                    mv.visitVarInsn(Opcodes.ILOAD, evalControlFlowTypeSlot);
                    mv.visitInsn(Opcodes.ICONST_2); // LAST/NEXT/REDO propagate
                    mv.visitJumpInsn(Opcodes.IF_ICMPLE, normalReturn);
                    mv.visitVarInsn(Opcodes.ILOAD, evalControlFlowTypeSlot);
                    mv.visitLdcInsn(5);  // RETURN.ordinal() = 5
                    mv.visitJumpInsn(Opcodes.IF_ICMPEQ, normalReturn);  // RETURN → propagate

                    mv.visitLabel(evalBoundaryError);

                    // GOTO and TAILCALL cannot cross an eval-block boundary.
                    mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                    mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
                    int msgSlot = ctx.symbolTable.allocateLocalVariable();

                    // msg = marker.buildErrorMessage()
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitFieldInsn(Opcodes.GETFIELD,
                            "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                            "marker",
                            "Lorg/perlonjava/runtime/runtimetypes/ControlFlowMarker;");
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/ControlFlowMarker",
                            "buildErrorMessage",
                            "()Ljava/lang/String;",
                            false);
                    mv.visitVarInsn(Opcodes.ASTORE, msgSlot);

                    // $@ = msg
                    mv.visitLdcInsn("main::@");
                    mv.visitVarInsn(Opcodes.ALOAD, msgSlot);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "setGlobalVariable",
                            "(Ljava/lang/String;Ljava/lang/String;)V",
                            false);

                    // This marker path reports eval failure without throwing
                    // into catchBlock. Preserve its $@ through the common
                    // dynamic teardown epilogue as well.
                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitLdcInsn("main::@");
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                            "getGlobalVariable",
                            "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "<init>",
                            "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
                    mv.visitVarInsn(Opcodes.ASTORE, evalErrorSlot);

                    // Replace marker with undef/empty list
                    mv.visitInsn(Opcodes.POP);
                    Label evalBlockList = new Label();
                    Label evalBlockDone = new Label();
                    mv.visitVarInsn(Opcodes.ILOAD, 2);
                    mv.visitInsn(Opcodes.ICONST_2); // RuntimeContextType.LIST
                    mv.visitJumpInsn(Opcodes.IF_ICMPEQ, evalBlockList);

                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>", "()V", false);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
                    mv.visitJumpInsn(Opcodes.GOTO, evalBlockDone);

                    mv.visitLabel(evalBlockList);
                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);
                    mv.visitLabel(evalBlockDone);

                    // Materialize return value in local slot and jump to endCatch with empty stack.
                    mv.visitVarInsn(Opcodes.ASTORE, returnListSlot);

                    // Track eval depth for $^S: RuntimeCode.evalDepth--
                    emitEvalDepthDecrement(mv);

                    // Skip the success epilogue that clears $@.
                    // This path represents an eval failure (bad goto/other marker),
                    // so $@ must be preserved.
                    mv.visitJumpInsn(Opcodes.GOTO, endCatch);
                } else {
                    // A non-local RETURN from map/grep already ran its return-path
                    // lexical cleanup and carries a return value whose mortal
                    // owners must survive until the enclosing sub receives them.
                    mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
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
                    mv.visitLdcInsn(org.perlonjava.runtime.runtimetypes.ControlFlowType.RETURN.ordinal());
                    mv.visitJumpInsn(Opcodes.IF_ICMPEQ, normalReturn);

                    // A LAST/NEXT/REDO/GOTO marker abandons this Perl call
                    // frame even though it is represented as a return value,
                    // not a Java exception. Clean every lexical while the
                    // completed method symbol table and its JVM locals are
                    // still available, before the caller resumes the target.
                    // A RETURN marker carries a return value whose mortals must
                    // survive until the receiving call boundary consumes them.
                    EmitStatement.emitLoopControlScopeExit(ctx, 0, false);
                    Label skipNonLocalReturnFlush = new Label();
                    mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                    mv.visitTypeInsn(Opcodes.CHECKCAST, "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList");
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeControlFlowList",
                            "getControlFlowType",
                            "()Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;",
                            false);
                    mv.visitFieldInsn(Opcodes.GETSTATIC,
                            "org/perlonjava/runtime/runtimetypes/ControlFlowType",
                            "RETURN",
                            "Lorg/perlonjava/runtime/runtimetypes/ControlFlowType;");
                    mv.visitJumpInsn(Opcodes.IF_ACMPEQ, skipNonLocalReturnFlush);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/MortalList",
                            "flushAboveMark", "()V", false);
                    mv.visitLabel(skipNonLocalReturnFlush);
                }
                // For non-eval subs: marker just propagates (falls through to return)

                // Normal return (or propagate marker for non-eval subs)
                mv.visitLabel(normalReturn);
            }  // End of if (ENABLE_TAILCALL_TRAMPOLINE)

            if (useTryCatch) {
                // --------------------------------
                // End of the try block (includes epilogue/trampoline)
                // --------------------------------
                mv.visitLabel(tryEnd);

                // Track eval depth for $^S: RuntimeCode.evalDepth--
                emitEvalDepthDecrement(mv);

                // Jump over the catch block if no exception occurs
                mv.visitJumpInsn(Opcodes.GOTO, endCatch);

                // Start of the catch block
                mv.visitLabel(catchBlock);

                // Direct JVM-to-JVM calls do not pass through RuntimeCode.apply.
                // Remove generated frames that were bypassed by this eval catch.
                mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitVarInsn(Opcodes.ILOAD, evalJvmFrameDepthSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "unwindJvmFramesToDepth",
                        "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;I)V", false);

                // Re-throw PerlNonLocalReturnException - eval BLOCK must not catch non-local returns
                // from map/grep blocks. The Throwable is on the stack.
                mv.visitInsn(Opcodes.DUP);
                mv.visitTypeInsn(Opcodes.INSTANCEOF,
                        "org/perlonjava/runtime/runtimetypes/PerlNonLocalReturnException");
                Label notNonLocalReturn = new Label();
                mv.visitJumpInsn(Opcodes.IFEQ, notNonLocalReturn);
                // Untargeted map/grep return belongs to this eval boundary.
                // A targeted try/finally return continues to its containing CV.
                mv.visitInsn(Opcodes.DUP);
                mv.visitTypeInsn(Opcodes.CHECKCAST,
                        "org/perlonjava/runtime/runtimetypes/PerlNonLocalReturnException");
                mv.visitFieldInsn(Opcodes.GETFIELD,
                        "org/perlonjava/runtime/runtimetypes/PerlNonLocalReturnException",
                        "targetCode", "Lorg/perlonjava/runtime/runtimetypes/RuntimeCode;");
                Label targetedReturn = new Label();
                mv.visitJumpInsn(Opcodes.IFNONNULL, targetedReturn);
                mv.visitTypeInsn(Opcodes.CHECKCAST,
                        "org/perlonjava/runtime/runtimetypes/PerlNonLocalReturnException");
                java.util.List<Integer> returnCleanupLocals = evalCleanupLocals == null
                        ? java.util.List.of() : new java.util.ArrayList<>(
                                new java.util.LinkedHashSet<>(evalCleanupLocals));
                mv.visitLdcInsn(returnCleanupLocals.size());
                mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                for (int i = 0; i < returnCleanupLocals.size(); i++) {
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitLdcInsn(i);
                    mv.visitVarInsn(Opcodes.ALOAD, returnCleanupLocals.get(i));
                    mv.visitInsn(Opcodes.AASTORE);
                }
                mv.visitVarInsn(Opcodes.ILOAD, 2);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "finishEvalCallbackReturn",
                        "(Lorg/perlonjava/runtime/runtimetypes/PerlNonLocalReturnException;[Ljava/lang/Object;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeList;", false);
                mv.visitVarInsn(Opcodes.ASTORE, returnListSlot);
                // The eval boundary consumed the transfer and retained its
                // returned Perl owners, so discard temporary roots skipped
                // by the non-local return's emitted cleanup.
                mv.visitVarInsn(Opcodes.ILOAD, evalTemporaryRootDepthSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "restoreTemporaryRootDepth", "(I)V", false);
                mv.visitVarInsn(Opcodes.ILOAD, evalForeachSourceOwnerDepthSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "restoreForeachSourceOwnerDepth", "(I)V", false);
                emitEvalMethodInvocantCleanup(mv, ctx.javaClassInfo.jvmFrameStateSlot,
                        evalArgumentDepthSlot, evalMethodInvocantDepthSlot);
                emitEvalDepthDecrement(mv);
                mv.visitJumpInsn(Opcodes.GOTO, endCatch);
                mv.visitLabel(targetedReturn);
                mv.visitVarInsn(Opcodes.ASTORE, evalThrowableSlot);
                emitEvalMethodInvocantCleanup(mv, ctx.javaClassInfo.jvmFrameStateSlot,
                        evalArgumentDepthSlot, evalMethodInvocantDepthSlot);
                mv.visitVarInsn(Opcodes.ALOAD, ctx.javaClassInfo.jvmFrameStateSlot);
                mv.visitVarInsn(Opcodes.ALOAD, 0);
                mv.visitFieldInsn(Opcodes.GETFIELD, ctx.javaClassInfo.javaClassName,
                        "__SUB__", "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "popJvmFrame",
                        "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                        false);
                // Leave the target return's roots in place while it propagates;
                // its RuntimeCode.apply boundary restores its own entry depth.
                mv.visitVarInsn(Opcodes.ALOAD, evalThrowableSlot);
                mv.visitInsn(Opcodes.ATHROW);
                mv.visitLabel(notNonLocalReturn);

                mv.visitVarInsn(Opcodes.ASTORE, evalThrowableSlot);
                emitEvalMethodInvocantCleanup(mv, ctx.javaClassInfo.jvmFrameStateSlot,
                        evalArgumentDepthSlot, evalMethodInvocantDepthSlot);

                // Track eval depth for $^S: RuntimeCode.evalDepth--
                emitEvalDepthDecrement(mv);

                // Catch the throwable
                mv.visitVarInsn(Opcodes.ALOAD, evalThrowableSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/operators/WarnDie",
                        "catchEval",
                        "(Ljava/lang/Throwable;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitInsn(Opcodes.POP);

                // Generated block-return roots can be left behind when an
                // exception skips their emitted pop. Preserve caller roots
                // and discard only roots created inside this eval boundary.
                mv.visitVarInsn(Opcodes.ILOAD, evalTemporaryRootDepthSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "restoreTemporaryRootDepth", "(I)V", false);
                mv.visitVarInsn(Opcodes.ILOAD, evalForeachSourceOwnerDepthSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "restoreForeachSourceOwnerDepth", "(I)V", false);

                // Scope marks opened inside eval were bypassed by the thrown
                // exception. Restore the eval-entry boundary before the
                // explicit lexical cleanup below drains their releases.
                mv.visitVarInsn(Opcodes.ILOAD, evalMortalMarkDepthSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "restoreMarkDepth", "(I)V", false);

                // Scope-exit cleanup for lexical variables allocated inside the eval body.
                // When die throws a PerlDieException, Java exception handling jumps directly
                // to this catch handler, skipping the emitScopeExitNullStores calls that
                // would normally run at each block exit. This loop ensures DESTROY fires
                // for blessed objects that went out of scope during die. The recorded
                // locals are already in scope-teardown order: inner scopes are emitted
                // before their parents, and each scope's pad indices are sorted in Perl's
                // cleanup order. Keep the first occurrence when a local appears in more
                // than one enclosing scope's cleanup list.
                // Note: DestroyDispatch.doCallDestroy saves/restores $@ around DESTROY,
                // so this is safe to do before the $@ snapshot below.
                if (evalCleanupLocals != null && !evalCleanupLocals.isEmpty()) {
                    // De-duplicate indices while preserving recorded teardown order.
                    java.util.List<Integer> uniqueLocals = new java.util.ArrayList<>(
                            new java.util.LinkedHashSet<>(evalCleanupLocals));
                    for (int localIdx : uniqueLocals) {
                        mv.visitVarInsn(Opcodes.ALOAD, localIdx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/MortalList",
                                "evalExceptionScopeCleanup",
                                "(Ljava/lang/Object;)V", false);
                        String variableName = evalCleanupScalarNames == null
                                ? null : evalCleanupScalarNames.get(localIdx);
                        if (variableName != null) {
                            mv.visitVarInsn(Opcodes.ALOAD, localIdx);
                            mv.visitLdcInsn(variableName);
                            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                                    "unbindCurrentActiveLexical",
                                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;Ljava/lang/String;)V",
                                    false);
                        }
                        mv.visitVarInsn(Opcodes.ALOAD, localIdx);
                        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                                "org/perlonjava/runtime/runtimetypes/MyVarCleanupStack",
                                "unregister",
                                "(Ljava/lang/Object;)V", false);
                        mv.visitInsn(Opcodes.ACONST_NULL);
                        mv.visitVarInsn(Opcodes.ASTORE, localIdx);
                    }
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/MortalList",
                            "flush",
                            "()V", false);
                }

                // Save a snapshot of $@ so we can re-set it after DVM teardown
                // (DVM pop may restore `local $@` from a callee, clobbering $@)
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn("main::@");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                        "getGlobalVariable",
                        "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "<init>",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
                mv.visitVarInsn(Opcodes.ASTORE, evalErrorSlot);

                // Return undef/empty list from eval on error.
                Label evalCatchList = new Label();
                Label evalCatchDone = new Label();
                mv.visitVarInsn(Opcodes.ILOAD, 2);
                mv.visitInsn(Opcodes.ICONST_2); // RuntimeContextType.LIST
                mv.visitJumpInsn(Opcodes.IF_ICMPEQ, evalCatchList);

                // Scalar/void: RuntimeList(new RuntimeScalar())
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                mv.visitInsn(Opcodes.DUP);
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>", "()V", false);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
                mv.visitJumpInsn(Opcodes.GOTO, evalCatchDone);

                // List: new RuntimeList()
                mv.visitLabel(evalCatchList);
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);
                mv.visitLabel(evalCatchDone);

                // Materialize return value in local slot.
                mv.visitVarInsn(Opcodes.ASTORE, returnListSlot);

                // End of the catch block
                mv.visitLabel(endCatch);

                // Load the return value for the method epilogue.
                mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
            } else {
                // No try/catch: ensure the method epilogue sees the return value
                // on the operand stack.
                mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
            }

            // Materialize $1, $&, etc. into concrete scalars BEFORE restoring regex state.
            // A successfully guarded fresh numeric return cannot contain a lazy special
            // variable, so it can bypass both the active-frame scan and the materializer.
            Label materializeSpecialVars = null;
            Label materializedSpecialVars = null;
            if (ctx.javaClassInfo.readOnlyArgumentFreshScalarReturn
                    && ctx.javaClassInfo.readOnlyArgumentFlagSlot >= 0) {
                materializeSpecialVars = new Label();
                materializedSpecialVars = new Label();
                mv.visitVarInsn(Opcodes.ILOAD,
                        ctx.javaClassInfo.readOnlyArgumentFlagSlot);
                mv.visitJumpInsn(Opcodes.IFEQ, materializeSpecialVars);
                mv.visitJumpInsn(Opcodes.GOTO, materializedSpecialVars);
                mv.visitLabel(materializeSpecialVars);
            }
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "currentRawCallContext", "()I", false);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "materializeSpecialVarsInResult",
                    "(Lorg/perlonjava/runtime/runtimetypes/RuntimeList;I)V", false);
            if (materializedSpecialVars != null) {
                mv.visitLabel(materializedSpecialVars);
            }

            if (useTryCatch) {
                // For eval BLOCK, wrap the teardown in a try-catch to catch exceptions
                // from defer blocks. If a defer block throws, we need to:
                // 1. Catch the exception
                // 2. Set $@ to the new exception (last exception wins, Perl semantics)
                // 3. Return undef/empty list
                
                // Spill RuntimeList to slot before try block to keep stack clean
                mv.visitVarInsn(Opcodes.ASTORE, returnListSlot);
                
                Label teardownTryStart = new Label();
                Label teardownTryEnd = new Label();
                Label teardownCatch = new Label();
                Label teardownDone = new Label();

                mv.visitTryCatchBlock(teardownTryStart, teardownTryEnd, teardownCatch, "java/lang/Throwable");
                mv.visitLabel(teardownTryStart);

                // Teardown local variables — popToLocalLevel() also restores regex state
                // (RegexState was pushed onto the DVM stack at sub entry).
                Local.localTeardown(dynamicIndex, mv, jvmFrameStateSlot);

                // Deferred lexical cleanup runs after the eval body method
                // returns. Drain it here, before clearing $@, when doing so
                // cannot invalidate a reference returned by the eval.
                mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                        "flushEvalBlockCleanupForScalarResult",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V", false);

                mv.visitLabel(teardownTryEnd);

                // After DVM teardown, re-set $@ if we caught an eval error.
                // DVM pop may have restored `local $@` from a callee, clobbering
                // the error that catchEval set.
                Label skipErrorRestore = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, evalErrorSlot);
                mv.visitJumpInsn(Opcodes.IFNULL, skipErrorRestore);
                mv.visitLdcInsn("main::@");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                        "getGlobalVariable",
                        "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitVarInsn(Opcodes.ALOAD, evalErrorSlot);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "set",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitInsn(Opcodes.POP);
                mv.visitLabel(skipErrorRestore);

                mv.visitJumpInsn(Opcodes.GOTO, teardownDone);

                // Catch exceptions from defer blocks during teardown
                mv.visitLabel(teardownCatch);
                // Stack: [Throwable]

                // Set $@ to the new exception (last exception wins)
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/operators/WarnDie",
                        "catchEval",
                        "(Ljava/lang/Throwable;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitInsn(Opcodes.POP);

                // Save the new error
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn("main::@");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                        "getGlobalVariable",
                        "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "<init>",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
                mv.visitVarInsn(Opcodes.ASTORE, evalErrorSlot);

                // Create undef/empty list return value
                Label teardownCatchList = new Label();
                Label teardownCatchDone = new Label();
                mv.visitVarInsn(Opcodes.ILOAD, 2);
                mv.visitInsn(Opcodes.ICONST_2); // RuntimeContextType.LIST
                mv.visitJumpInsn(Opcodes.IF_ICMPEQ, teardownCatchList);

                // Scalar/void: RuntimeList(new RuntimeScalar())
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                mv.visitInsn(Opcodes.DUP);
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar", "<init>", "()V", false);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V", false);
                mv.visitJumpInsn(Opcodes.GOTO, teardownCatchDone);

                // List: new RuntimeList()
                mv.visitLabel(teardownCatchList);
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
                mv.visitInsn(Opcodes.DUP);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);
                mv.visitLabel(teardownCatchDone);

                // Store new return value
                mv.visitVarInsn(Opcodes.ASTORE, returnListSlot);

                // Restore $@ from saved slot
                mv.visitLdcInsn("main::@");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                        "getGlobalVariable",
                        "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitVarInsn(Opcodes.ALOAD, evalErrorSlot);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "set",
                        "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                mv.visitInsn(Opcodes.POP);

                // Both paths join here with empty stack
                mv.visitLabel(teardownDone);

                // A successful eval clears nested eval errors only after
                // dynamic teardown and deferred DESTROY have completed. Failed
                // evals have an error in evalErrorSlot and retain it.
                Label preserveTeardownError = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, evalErrorSlot);
                mv.visitJumpInsn(Opcodes.IFNONNULL, preserveTeardownError);
                mv.visitLdcInsn("main::@");
                mv.visitLdcInsn("");
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                        "setGlobalVariable",
                        "(Ljava/lang/String;Ljava/lang/String;)V", false);
                mv.visitLabel(preserveTeardownError);

                // Load the return value for ARETURN
                mv.visitVarInsn(Opcodes.ALOAD, returnListSlot);
            } else {
                // No try-catch: just do the teardown
                // Teardown local variables — popToLocalLevel() also restores regex state
                // (RegexState was pushed onto the DVM stack at sub entry).
                Local.localTeardown(dynamicIndex, mv, jvmFrameStateSlot);
            }

            mv.visitVarInsn(Opcodes.ALOAD, jvmFrameStateSlot);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, ctx.javaClassInfo.javaClassName,
                    "__SUB__", "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                    "popJvmFrame",
                    "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)V",
                    false);
            mv.visitInsn(Opcodes.ARETURN); // Returns an Object

            mv.visitLabel(deferredSlotInit);
            for (int i = preInitTempLocalsEstimatedEnd;
                 i < ctx.symbolTable.getCurrentLocalVariableIndex(); i++) {
                mv.visitInsn(Opcodes.ACONST_NULL);
                mv.visitVarInsn(Opcodes.ASTORE, i);
            }
            mv.visitJumpInsn(Opcodes.GOTO, bodyStartAfterSlotInit);

            mv.visitMaxs(0, 0); // Automatically computed
            mv.visitEnd();
            if (COALESCE_LOCAL_SLOTS) {
                // Slots 0..2 are this, @_ and the call context.
                LocalSlotCoalescer.coalesce(applyNode, 3);
            }
            try {
                applyNode.accept(cw);
            } catch (RuntimeException frameFailure) {
                if (asmDebug) {
                    // Frame computation failed: the finished class does not exist, so
                    // print the method as emitted.
                    org.objectweb.asm.util.Textifier textifier = new org.objectweb.asm.util.Textifier();
                    applyNode.accept(new org.objectweb.asm.util.TraceMethodVisitor(textifier));
                    textifier.print(new PrintWriter(System.err, true));
                }
                throw frameFailure;
            }

            // Initialize warning metadata and the compiled format-expression
            // templates collected while the apply method was emitted.
            MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            clinit.visitCode();
            clinit.visitLdcInsn(className.replace('/', '.'));
            clinit.visitLdcInsn(warningBits);
            clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/WarningBitsRegistry",
                    "register",
                    "(Ljava/lang/String;Ljava/lang/String;)V", false);
            for (Map.Entry<String, String> entry
                    : ctx.javaClassInfo.getFormatExpressionFields().entrySet()) {
                clinit.visitLdcInsn(entry.getKey());
                clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/RuntimeFormatExpressionRegistry",
                        "take", "(Ljava/lang/String;)Ljava/util/List;", false);
                clinit.visitFieldInsn(Opcodes.PUTSTATIC, className, entry.getValue(),
                        "Ljava/util/List;");
            }
            clinit.visitInsn(Opcodes.RETURN);
            clinit.visitMaxs(0, 0);
            clinit.visitEnd();

            // Complete the class
            cw.visitEnd();
            classData = cw.toByteArray(); // Generate the bytecode

            // Phase 4 — Method-Size Threshold: Route Oversized Eval Methods to the Interpreter.
            // DO NOT REMOVE: without this block the DBIx::Class test suite times out
            // (200+ s instead of ~7 s) under even moderate CPU load.
            //
            // === THE BUG THIS PREVENTS ===
            //
            // Symptom: t/96_is_deteministic_value.t (DBIx::Class) is killed by the
            //   TAP harness after 300 s with no output.
            //
            // Root-cause cascade:
            //   1. CPU pressure slows JVM warm-up → methods stay in interpreted mode
            //      longer than usual before becoming "hot".
            //   2. Sub::Quote / Moo string-eval'd accessor methods become hot and are
            //      submitted to the C1 JIT compiler.
            //   3. C1 fails with: "out of virtual registers in linear scan"
            //      (observed at compileIds 4980 and 6224 in C1 compile logs).
            //   4. JVM marks those methods as "not compilable"; they run permanently
            //      in interpreted mode — ~50× slower than compiled code.
            //   5. The hot path through SQL::Abstract grinds to a halt; test takes
            //      200+ seconds → TAP harness SIGKILL.
            //
            // === WHY THE INTERPRETER IS BETTER HERE ===
            //
            // The PerlOnJava interpreter is ~5–20× slower than JIT-compiled code.
            // The C1 failure path is ~50× slower.
            // For the 7 affected methods, using the interpreter is therefore
            // *faster* than letting the JVM attempt (and fail) JIT compilation.
            //
            // === WHICH METHODS ARE AFFECTED ===
            //
            // Exactly 7 Sub::Quote / Moo-generated methods in the DBIx::Class run
            // exceed the 9 KB threshold.  The smallest is 9,043 bytes; the largest
            // is 36,554 bytes.  These methods contain inlined attribute-accessor
            // logic — genuine Perl code, not PerlOnJava overhead — so no bytecode-
            // reduction technique can shrink them below the C1 danger zone.
            //
            // === HOW THE FALLBACK IS TRIGGERED ===
            //
            // Throwing a RuntimeException whose message contains the literal string
            //   "requires interpreter fallback"
            // is the established protocol in this codebase.  The exception propagates
            // up through getBytecodeInternal() (note the early re-throw in its
            // RuntimeException catch) and is caught by createRuntimeCode(), which
            // delegates to PerlLanguageProvider.checkForInterpreterFallback().
            // That method matches the substring and re-runs the code through the
            // PerlOnJava interpreter instead of the JVM class loader.
            //
            // === WHY EVAL-GENERATED CODE ONLY (isEvalCode guard) ===
            //
            // Regular Perl source files (e.g. unit-test bodies) also produce large
            // methods — up to 16 KB — but they run correctly on the JVM backend.
            // Those same files FAIL on the interpreter due to known parity gaps
            // (e.g. "local", tied variables).  Applying the threshold to non-eval
            // code would therefore swap a "works fine" JVM path for a broken
            // interpreter path, causing regressions in dozens of unit tests.
            // String-eval'd code (fileName starts with "(eval ") is exactly the
            // Sub::Quote / Moo path where the interpreter fallback is known to work.
            //
            // === GUARD ORDER (cheapest first) ===
            //
            //   Step 1 — filename check (O(1)):   isEvalCode = fileName.startsWith("(eval ")
            //   Step 2 — class-size pre-filter (O(1)): classData.length > threshold
            //             (a class file is always ≥ its largest method's code, so a
            //             small class cannot contain an oversized method — skip parse)
            //   Step 3 — parse the class file to get the *exact* Code-attribute length
            //
            // Why classData.length alone (step 2) cannot be the final gate:
            //   Sub::Quote classes have a constant pool that is 1.3×–4.9× the method
            //   code size (measured: 9 KB code → 23 KB class; 7.7 KB code → 32 KB
            //   class).  No single classData.length cutoff can reliably separate
            //   "code > 9 KB" from "code < 7 KB" — the ranges overlap when the
            //   constant pool varies.  Step 3 (bytecode parsing) is required.
            //   The parse itself is cheap: O(classData.length), a few microseconds,
            //   and it is only reached for the small number of large eval classes.

            // Step 1 — filename check (O(1), no class parsing)
            String srcFileName = ctx.compilerOptions != null ? ctx.compilerOptions.fileName : null;
            boolean isEvalCode = srcFileName != null && srcFileName.startsWith("(eval ");

            String bytecodeSizeDebug = System.getenv("JPERL_BYTECODE_SIZE_DEBUG");
            boolean sizeDebugEnabled = bytecodeSizeDebug != null && !bytecodeSizeDebug.isEmpty();

            // Early exit: not eval-generated code and debug not requested — nothing to do.
            if (sizeDebugEnabled || isEvalCode) {
                // Default: 9 000 bytes — catches all 7 Sub::Quote methods (smallest: 9 043 B).
                // Override with JPERL_MAX_METHOD_BYTES (large number disables the threshold).
                int maxMethodBytesThreshold = 9_000;
                if (isEvalCode) {
                    String maxBytesEnv = System.getenv("JPERL_MAX_METHOD_BYTES");
                    if (maxBytesEnv != null && !maxBytesEnv.isEmpty()) maxMethodBytesThreshold = Integer.parseInt(maxBytesEnv);
                }

                // Step 2 — class size pre-filter (O(1)).
                // classData.length >= method_code_length always, so if classData is small
                // enough no method inside can exceed the threshold — skip parsing.
                if (sizeDebugEnabled || classData.length > maxMethodBytesThreshold) {
                    // Step 3 — parse the class file to get the exact method code length.
                    try {
                        if (sizeDebugEnabled) {
                            System.err.println("BYTECODE_SIZE class=" + className + " bytes=" + classData.length);
                        }

                        java.io.DataInputStream in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(classData));
                        int magic = in.readInt();
                        if (magic != 0xCAFEBABE) {
                            throw new RuntimeException("Bad class magic");
                        }
                        in.readUnsignedShort(); // minor
                        in.readUnsignedShort(); // major

                    int cpCount = in.readUnsignedShort();
                    String[] utf8 = new String[cpCount];
                    for (int i = 1; i < cpCount; i++) {
                        int tag = in.readUnsignedByte();
                        switch (tag) {
                            case 1: { // Utf8
                                int len = in.readUnsignedShort();
                                byte[] buf = new byte[len];
                                in.readFully(buf);
                                utf8[i] = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
                                break;
                            }
                            case 3: // Integer
                            case 4: // Float
                                in.readInt();
                                break;
                            case 5: // Long
                            case 6: // Double
                                in.readLong();
                                i++; // takes two cp slots
                                break;
                            case 7: // Class
                            case 8: // String
                            case 16: // MethodType
                            case 19: // Module
                            case 20: // Package
                                in.readUnsignedShort();
                                break;
                            case 9: // Fieldref
                            case 10: // Methodref
                            case 11: // InterfaceMethodref
                            case 12: // NameAndType
                            case 18: // InvokeDynamic
                                in.readUnsignedShort();
                                in.readUnsignedShort();
                                break;
                            case 15: // MethodHandle
                                in.readUnsignedByte();
                                in.readUnsignedShort();
                                break;
                            case 17: // Dynamic
                                in.readUnsignedShort();
                                in.readUnsignedShort();
                                break;
                            default:
                                throw new RuntimeException("Unknown constant pool tag: " + tag);
                        }
                    }

                    in.readUnsignedShort(); // access_flags
                    in.readUnsignedShort(); // this_class
                    in.readUnsignedShort(); // super_class

                    int interfacesCount = in.readUnsignedShort();
                    for (int i = 0; i < interfacesCount; i++) {
                        in.readUnsignedShort();
                    }

                    int fieldsCount = in.readUnsignedShort();
                    for (int i = 0; i < fieldsCount; i++) {
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        int ac = in.readUnsignedShort();
                        for (int a = 0; a < ac; a++) {
                            in.readUnsignedShort();
                            int alen = in.readInt();
                            in.skipBytes(alen);
                        }
                    }

                    int methodsCount = in.readUnsignedShort();
                    long maxCodeLen = -1;
                    for (int i = 0; i < methodsCount; i++) {
                        in.readUnsignedShort(); // access
                        int nameIdx = in.readUnsignedShort();
                        int descIdx = in.readUnsignedShort();
                        String mName = (nameIdx > 0 && nameIdx < utf8.length) ? utf8[nameIdx] : ("#" + nameIdx);
                        String mDesc = (descIdx > 0 && descIdx < utf8.length) ? utf8[descIdx] : ("#" + descIdx);
                        int ac = in.readUnsignedShort();
                        long codeLen = -1;
                        for (int a = 0; a < ac; a++) {
                            int attrNameIdx = in.readUnsignedShort();
                            String attrName = (attrNameIdx > 0 && attrNameIdx < utf8.length) ? utf8[attrNameIdx] : null;
                            int alen = in.readInt();
                            if ("Code".equals(attrName)) {
                                in.readUnsignedShort(); // max_stack
                                in.readUnsignedShort(); // max_locals
                                codeLen = Integer.toUnsignedLong(in.readInt());
                                // Skip rest of Code attribute
                                in.skipBytes((int) codeLen);
                                int exCount = in.readUnsignedShort();
                                in.skipBytes(exCount * 8);
                                int codeAttrCount = in.readUnsignedShort();
                                for (int ca = 0; ca < codeAttrCount; ca++) {
                                    in.readUnsignedShort();
                                    int calen = in.readInt();
                                    in.skipBytes(calen);
                                }
                            } else {
                                in.skipBytes(alen);
                            }
                        }

                        if (codeLen >= 0) {
                            if (codeLen > maxCodeLen) {
                                maxCodeLen = codeLen;
                            }
                            if (sizeDebugEnabled) {
                                boolean isApply = "apply".equals(mName);
                                boolean isLarge = codeLen >= 30000;
                                if (isApply || isLarge) {
                                    System.err.println("BYTECODE_SIZE method=" + mName + mDesc + " code_bytes=" + codeLen);
                                }
                            }
                        }
                    }

                    if (sizeDebugEnabled && maxCodeLen >= 0) {
                        System.err.println("BYTECODE_SIZE max_code_bytes=" + maxCodeLen);
                    }

                    // Phase 4 — trigger interpreter fallback for oversized eval methods.
                    //
                    // The literal substring "requires interpreter fallback" in the exception
                    // message is load-bearing: PerlLanguageProvider.checkForInterpreterFallback()
                    // matches it to route this code to the PerlOnJava interpreter instead of the
                    // JVM class loader.  Do NOT change this string without updating that method.
                    //
                    // Why this is safe: C1 JIT fails (~50× slowdown) for these methods anyway;
                    // the interpreter (~5–20× slower than JIT) is faster than the failure path.
                    // See the large comment block above for the full explanation.
                    if (maxCodeLen > maxMethodBytesThreshold) {
                        throw new RuntimeException(
                                "Method too large for reliable JIT: " + maxCodeLen
                                + " bytes (threshold=" + maxMethodBytesThreshold + "). "
                                + "requires interpreter fallback");
                    }
                } catch (RuntimeException re) {
                    // Re-throw so the "requires interpreter fallback" exception above reaches
                    // createRuntimeCode() → checkForInterpreterFallback().  Do NOT swallow it.
                    throw re;
                } catch (Throwable ignored) {
                    // Ignore parse errors; class will be loaded as-is
                }
                } // end step-2 if (classData.length > threshold)
            } // end step-1 if (isEvalCode || sizeDebugEnabled)

            if (asmDebug && asmDebugClassMatches && asmDebugClassFilter != null && !asmDebugClassFilter.isEmpty()) {
                try {
                    Path outDir = Paths.get(System.getProperty("java.io.tmpdir"), "perlonjava-asm");
                    Path outFile = outDir.resolve(className + ".class");
                    Files.createDirectories(outFile.getParent());
                    Files.write(outFile, classData);
                } catch (Throwable ignored) {
                }
            }

            if (ctx.compilerOptions.disassembleEnabled) {
                // Disassemble the bytecode for debugging purposes
                ClassReader cr = new ClassReader(classData);
                PrintWriter pw = new PrintWriter(System.out);
                TraceClassVisitor tcv = new TraceClassVisitor(pw);
                cr.accept(tcv, ClassReader.EXPAND_FRAMES);
                pw.flush();
            }

            if (asmDebug && !disableFrames && asmDebugClassMatches && asmDebugClassFilter != null && !asmDebugClassFilter.isEmpty()) {
                try {
                    ClassReader cr = new ClassReader(classData);

                    PrintWriter pw = new PrintWriter(System.err);
                    TraceClassVisitor tcv = new TraceClassVisitor(pw);
                    cr.accept(tcv, ClassReader.EXPAND_FRAMES);
                    pw.flush();

                    PrintWriter verifyPw = new PrintWriter(System.err);
                    String thisClassNameDot = className.replace('/', '.');
                    final byte[] verifyClassData = classData;
                    ClassLoader verifyLoader = new ClassLoader(GlobalVariable.getGlobalClassLoader()) {
                        @Override
                        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                            if (name.equals(thisClassNameDot)) {
                                synchronized (getClassLoadingLock(name)) {
                                    Class<?> loaded = findLoadedClass(name);
                                    if (loaded == null) {
                                        loaded = defineClass(name, verifyClassData, 0, verifyClassData.length);
                                    }
                                    if (resolve) {
                                        resolveClass(loaded);
                                    }
                                    return loaded;
                                }
                            }
                            return super.loadClass(name, resolve);
                        }
                    };

                    try {
                        CheckClassAdapter.verify(cr, verifyLoader, true, verifyPw);
                    } catch (Throwable verifyErr) {
                        verifyErr.printStackTrace(verifyPw);
                    }
                    verifyPw.flush();
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }

            if (asmDebug && disableFrames && asmDebugClassMatches) {
                try {
                    ClassReader cr = new ClassReader(classData);

                    PrintWriter pw = new PrintWriter(System.err);
                    TraceClassVisitor tcv = new TraceClassVisitor(pw);
                    cr.accept(tcv, ClassReader.EXPAND_FRAMES);
                    pw.flush();

                    PrintWriter verifyPw = new PrintWriter(System.err);
                    String thisClassNameDot = className.replace('/', '.');
                    final byte[] verifyClassData = classData;
                    ClassLoader verifyLoader = new ClassLoader(GlobalVariable.getGlobalClassLoader()) {
                        @Override
                        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                            if (name.equals(thisClassNameDot)) {
                                synchronized (getClassLoadingLock(name)) {
                                    Class<?> loaded = findLoadedClass(name);
                                    if (loaded == null) {
                                        loaded = defineClass(name, verifyClassData, 0, verifyClassData.length);
                                    }
                                    if (resolve) {
                                        resolveClass(loaded);
                                    }
                                    return loaded;
                                }
                            }
                            return super.loadClass(name, resolve);
                        }
                    };

                    boolean verified = false;
                    try {
                        CheckClassAdapter.verify(cr, verifyLoader, true, verifyPw);
                        verified = true;
                    } catch (Throwable verifyErr) {
                        verifyErr.printStackTrace(verifyPw);
                    }
                    verifyPw.flush();

                    // Always run a classloader-free verifier pass to get a concrete method/instruction index.
                    // CheckClassAdapter.verify() can fail or be noisy when it cannot load generated anon classes.
                    debugAnalyzeWithBasicInterpreter(cr, verifyPw);
                    verifyPw.flush();
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }

            if (asmDebug && !disableFrames && asmDebugClassMatches
                    && asmDebugClassFilter != null && !asmDebugClassFilter.isEmpty()) {
                try {
                    ClassReader cr = new ClassReader(classData);

                    PrintWriter pw = new PrintWriter(System.err);
                    TraceClassVisitor tcv = new TraceClassVisitor(pw);
                    cr.accept(tcv, ClassReader.EXPAND_FRAMES);
                    pw.flush();

                    PrintWriter verifyPw = new PrintWriter(System.err);
                    String thisClassNameDot = className.replace('/', '.');
                    final byte[] verifyClassData = classData;
                    ClassLoader verifyLoader = new ClassLoader(GlobalVariable.getGlobalClassLoader()) {
                        @Override
                        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                            if (name.equals(thisClassNameDot)) {
                                synchronized (getClassLoadingLock(name)) {
                                    Class<?> loaded = findLoadedClass(name);
                                    if (loaded == null) {
                                        loaded = defineClass(name, verifyClassData, 0, verifyClassData.length);
                                    }
                                    if (resolve) {
                                        resolveClass(loaded);
                                    }
                                    return loaded;
                                }
                            }
                            return super.loadClass(name, resolve);
                        }
                    };

                    try {
                        CheckClassAdapter.verify(cr, verifyLoader, true, verifyPw);
                    } catch (Throwable verifyErr) {
                        verifyErr.printStackTrace(verifyPw);
                    }
                    verifyPw.flush();

                    debugAnalyzeWithBasicInterpreter(cr, verifyPw);
                    verifyPw.flush();
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }
            if (stableHashMutationMethodKeys != null) {
                RuntimeCode.registerStableHashMutationMethod(
                        className, stableHashMutationMethodKeys);
            }
            return classData;
        } catch (ArrayIndexOutOfBoundsException e) {
            if (!disableFrames) {
                throw e;
            }
            e.printStackTrace();
            throw new PerlCompilerException(
                    ast.getIndex(),
                    "Internal compiler error: Failed to generate bytecode. " +
                            "This may indicate an issue with the generated code structure. " +
                            "Original error: " + e.getMessage(),
                    ctx.errorUtil);
        } catch (NegativeArraySizeException e) {
            // Special handling for ASM frame computation errors
            // Print stack trace to help debug the issue
            e.printStackTrace();
            if (asmDebug) {
                try {
                    String failingClass = (ctx != null && ctx.javaClassInfo != null)
                            ? ctx.javaClassInfo.javaClassName
                            : "<unknown>";
                    int failingIndex = ast != null ? ast.getIndex() : -1;
                    String fileName = (ctx != null && ctx.errorUtil != null) ? ctx.errorUtil.getFileName() : "<unknown>";
                    System.err.printf(
                            "ASM frame compute crash in generated class: %s (astIndex=%d, at %s)\n",
                            failingClass,
                            failingIndex,
                            fileName);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
                try {
                    if (ctx != null && ctx.javaClassInfo != null) {
                        String previousName = ctx.javaClassInfo.javaClassName;
                        ctx.javaClassInfo = new JavaClassInfo();
                        ctx.javaClassInfo.javaClassName = previousName;
                        ctx.clearContextCache();
                    }
                    getBytecodeInternal(ctx, ast, useTryCatch, true);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }
            String formattedError = String.format(
                    "ASM bytecode generation failed: %s\n" +
                            "This typically occurs when:\n" +
                            "  - The method is too complex (too many local variables or deep nesting)\n" +
                            "  - Invalid bytecode was generated (incorrect stack manipulation)\n" +
                            "  - The computed max stack/locals size is incorrect\n" +
                            "Consider simplifying the subroutine or breaking it into smaller parts.",
                    e.getMessage()
            );
            throw new PerlCompilerException(
                    ast.getIndex(),
                    formattedError,
                    ctx.errorUtil);
        } catch (PerlCompilerException e) {
            throw e;
        } catch (MethodTooLargeException e) {
            // Let this propagate so getBytecode() can attempt large-code refactoring and retry.
            throw e;
        } catch (RuntimeException e) {
            // Phase 4: threshold exception — let it propagate cleanly without wrapping so that
            // createRuntimeCode() catches it and routes to the interpreter with a clear message.
            if (e.getMessage() != null && e.getMessage().contains("requires interpreter fallback")) {
                throw e;
            }
            // Enhanced error message with debugging information
            StringBuilder errorMsg = new StringBuilder();
            errorMsg.append(String.format(
                    "Unexpected runtime error during bytecode generation\n" +
                            "Class: %s\n" +
                            "Method: %s\n" +
                            "AST Node: %s\n" +
                            "Actual bytecode size: %d bytes (limit: 65535)\n" +
                            "Error: %s\n",
                    className,
                    methodName,
                    ast.getClass().getSimpleName(),
                    classData != null ? classData.length : 0,
                    e.getMessage()
            ));

            // Add refactoring information if available
            if (ast instanceof BlockNode blockNode) {
                Object estimatedSize = blockNode.getAnnotation("estimatedBytecodeSize");
                Object skipReason = blockNode.getAnnotation("refactorSkipReason");

                if (estimatedSize != null) {
                    errorMsg.append(String.format("Estimated bytecode size: %s bytes\n", estimatedSize));
                }
                if (skipReason != null) {
                    errorMsg.append(String.format("Refactoring status: %s\n", skipReason));
                }
            }

            errorMsg.append("Hint: If this is a 'Method too large' error after automatic refactoring,\n");
            errorMsg.append("      the code may be too complex to compile. Consider splitting into smaller methods.");

            throw new PerlCompilerException(
                    ast.getIndex(),
                    errorMsg.toString(),
                    ctx.errorUtil,
                    e);
        }

    }

    private static void emitClosureCloneMetadata(
            ClassWriter cw, String className, String[] env, String constructorDescriptor) {
        String base = "org/perlonjava/runtime/runtimetypes/RuntimeBase";
        String scalar = "org/perlonjava/runtime/runtimetypes/RuntimeScalar";
        String cloneable = "org/perlonjava/runtime/runtimetypes/CloneablePerlSubroutine";
        int captureCount = Math.max(0, env.length - skipVariables);

        MethodVisitor values = cw.visitMethod(Opcodes.ACC_PUBLIC, "capturedValues",
                "()[L" + base + ";", null, null);
        values.visitCode();
        pushInt(values, captureCount);
        values.visitTypeInsn(Opcodes.ANEWARRAY, base);
        for (int i = skipVariables; i < env.length; i++) {
            values.visitInsn(Opcodes.DUP);
            pushInt(values, i - skipVariables);
            if (env[i] == null || env[i].isEmpty()) {
                values.visitInsn(Opcodes.ACONST_NULL);
            } else {
                values.visitVarInsn(Opcodes.ALOAD, 0);
                values.visitFieldInsn(Opcodes.GETFIELD, className, env[i], getVariableDescriptor(env[i]));
            }
            values.visitInsn(Opcodes.AASTORE);
        }
        values.visitInsn(Opcodes.ARETURN);
        values.visitMaxs(0, 0);
        values.visitEnd();

        MethodVisitor clone = cw.visitMethod(Opcodes.ACC_PUBLIC, "cloneWithCaptures",
                "([L" + base + ";)L" + cloneable + ";", null, null);
        clone.visitCode();
        clone.visitTypeInsn(Opcodes.NEW, className);
        clone.visitInsn(Opcodes.DUP);
        for (int i = skipVariables; i < env.length; i++) {
            clone.visitVarInsn(Opcodes.ALOAD, 1);
            pushInt(clone, i - skipVariables);
            clone.visitInsn(Opcodes.AALOAD);
            String descriptor = getVariableDescriptor(env[i]);
            clone.visitTypeInsn(Opcodes.CHECKCAST, descriptor.substring(1, descriptor.length() - 1));
        }
        clone.visitMethodInsn(Opcodes.INVOKESPECIAL, className, "<init>", constructorDescriptor, false);
        clone.visitInsn(Opcodes.ARETURN);
        clone.visitMaxs(0, 0);
        clone.visitEnd();

        MethodVisitor self = cw.visitMethod(Opcodes.ACC_PUBLIC, "setSelfReference",
                "(L" + scalar + ";)V", null, null);
        self.visitCode();
        self.visitVarInsn(Opcodes.ALOAD, 0);
        self.visitVarInsn(Opcodes.ALOAD, 1);
        self.visitFieldInsn(Opcodes.PUTFIELD, className, "__SUB__", "L" + scalar + ";");
        self.visitInsn(Opcodes.RETURN);
        self.visitMaxs(0, 0);
        self.visitEnd();
    }

    private static void pushInt(MethodVisitor mv, int value) {
        if (value >= -1 && value <= 5) {
            mv.visitInsn(Opcodes.ICONST_0 + value);
        } else if (value <= Byte.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.BIPUSH, value);
        } else if (value <= Short.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.SIPUSH, value);
        } else {
            mv.visitLdcInsn(value);
        }
    }

    /**
     * Loads the generated bytecode into the JVM using a global class loader.
     *
     * <p>This method uses a shared global class loader to define classes, which enables
     * direct instantiation of generated classes using NEW bytecode instructions instead
     * of reflection. This significantly improves performance for operations that create
     * many anonymous subroutines (like map, grep, etc.).</p>
     *
     * <p>The tradeoff is that classes remain loaded until the global class loader is
     * replaced (via {@link GlobalVariable#resetAllGlobals()}). This is acceptable for
     * most use cases but should be considered for long-running applications that
     * generate many unique anonymous subroutines.</p>
     *
     * @param ctx       The emitter context containing the class information
     * @param classData The bytecode of the generated class
     * @return The loaded Class object
     */
    public static Class<?> loadBytecode(EmitterContext ctx, byte[] classData) {
        // Use the runtime's class loader so its generated classes share one namespace.
        CustomClassLoader loader = GlobalVariable.getGlobalClassLoader();

        // Create a "Java" class name with dots instead of slashes
        String javaClassNameDot = ctx.javaClassInfo.javaClassName.replace('/', '.');

        // Define the class using the global class loader
        return loader.defineClass(javaClassNameDot, classData);
    }

    /**
     * Unified factory method that returns RuntimeCode (either CompiledCode or InterpretedCode).
     * <p>
     * This is the NEW API that replaces createClassWithMethod() for most use cases.
     * It handles the "Method too large" exception by falling back to the interpreter.
     * The interpreter fallback is ENABLED BY DEFAULT and can be disabled by setting
     * JPERL_DISABLE_INTERPRETER_FALLBACK environment variable.
     * <p>
     * DESIGN:
     * - Try compiler first (createClassWithMethod)
     * - On MethodTooLargeException: fall back to interpreter (unless disabled)
     * - Return CompiledCode or InterpretedCode (both extend RuntimeCode)
     * - Call sites work with RuntimeCode interface, don't need to know which backend was used
     *
     * @param ctx         The emitter context containing information for code generation
     * @param ast         The abstract syntax tree representing the method body
     * @param useTryCatch Flag to enable try-catch in the generated class (for eval operator)
     * @return RuntimeCode that can be either CompiledCode or InterpretedCode
     */
    public static RuntimeCode createRuntimeCode(
            EmitterContext ctx, Node ast, boolean useTryCatch) {
        // Ensure block-level regex save/restore is skipped for the outermost block of a sub/method.
        // For anonymous subs this is set by SubroutineNode constructor, but for named subs the block
        // is passed directly here without going through SubroutineNode.
        ast.setAnnotation("blockIsSubroutine", true);
        // Keep the lvalue property on the context as well as the AST.  The
        // interpreter backend receives this block directly, so it cannot rely
        // on the enclosing SubroutineNode to carry the annotation.
        ctx.isLvalueSubroutine = Boolean.TRUE.equals(ast.getAnnotation("subroutineIsLvalue"));
        if (Boolean.TRUE.equals(ast.getAnnotation("futureAsyncAwaitSub"))) {
            InterpretedCode code = compileToInterpreter(ast, ctx, useTryCatch);
            preservePristineArgsSnapshotMetadata(code, ctx);
            code.applySignatureMetadata(ast);
            code.futureAsyncAwaitSub = true;
            code.futureAsyncAwaitFutureClass =
                    (String) ast.getAnnotation("futureAsyncAwaitFutureClass");
            if (ast.getAnnotation("signatureMinArgs") instanceof Integer min) {
                code.signatureMinArgs = min;
                code.signatureMaxArgs = (Integer) ast.getAnnotation("signatureMaxArgs");
                code.signatureSubName = (String) ast.getAnnotation("signatureSubName");
            }
            return code;
        }
        if (ctx.compilerOptions.useInterpreter || RuntimeCode.FORCE_INTERPRETER) {
            ctx.javaClassInfo.pristineArgsSnapshotRequired =
                    org.perlonjava.frontend.analysis.PristineArgsSnapshotAnalysis
                            .requiresSnapshot(ast,
                                    (String) ast.getAnnotation("compiledSubroutineName"));
            RuntimeCode code = compileToInterpreter(ast, ctx, useTryCatch);
            preservePristineArgsSnapshotMetadata(code, ctx);
            code.applySignatureMetadata(ast);
            return code;
        }
        try {
            // Try compiler path
            Class<?> generatedClass = createClassWithMethod(ctx, ast, useTryCatch);
            if (SHOW_FALLBACK) {
                System.err.println("Note: JVM compilation succeeded.");
            }
            RuntimeCode code = wrapAsCompiledCode(generatedClass, ctx, ast);
            RuntimeBase[] padConstants = ctx.javaClassInfo.padConstants == null
                    ? new RuntimeBase[0]
                    : ctx.javaClassInfo.padConstants.toArray(new RuntimeBase[0]);
            if (padConstants.length != 0 || !ctx.javaClassInfo.embeddedPadConstants.isEmpty()) {
                code.installPadConstantTree(
                        ctx.javaClassInfo.javaClassName,
                        padConstants,
                        ctx.javaClassInfo.embeddedPadConstants,
                        ctx.javaClassInfo.embeddedPadConstantDescendants);
            }
            code.setJvmClosureFrameRequired(ctx.javaClassInfo.jvmClosureFrameRequired);
            code.setPristineArgsSnapshotRequired(
                    ctx.javaClassInfo.pristineArgsSnapshotRequired);
            code.applySignatureMetadata(ast);
            RuntimeCode.attachStableHashMutationMethod(
                    generatedClass.getName().replace('.', '/'), code);
            return code;

        } catch (MethodTooLargeException e) {
            if (USE_INTERPRETER_FALLBACK) {
                if (SHOW_FALLBACK) {
                    System.err.println(fallbackDiagnostic(ctx, ast, e));
                }
                RuntimeCode code = compileToInterpreter(ast, ctx, useTryCatch);
                discardUninstalledDirectCallDescriptors(ctx);
                preservePristineArgsSnapshotMetadata(code, ctx);
                code.applySignatureMetadata(ast);
                return code;
            }
            throw e;
        } catch (VerifyError | ClassFormatError e) {
            if (USE_INTERPRETER_FALLBACK) {
                if (SHOW_FALLBACK) {
                    System.err.println(fallbackDiagnostic(ctx, ast, e));
                }
                RuntimeCode code = compileToInterpreter(ast, ctx, useTryCatch);
                discardUninstalledDirectCallDescriptors(ctx);
                preservePristineArgsSnapshotMetadata(code, ctx);
                code.applySignatureMetadata(ast);
                return code;
            }
            throw new RuntimeException(e);
        } catch (PerlCompilerException e) {
            if (USE_INTERPRETER_FALLBACK && needsInterpreterFallback(e)) {
                if (SHOW_FALLBACK) {
                    System.err.println(fallbackDiagnostic(ctx, ast, e));
                }
                RuntimeCode code = compileToInterpreter(ast, ctx, useTryCatch);
                discardUninstalledDirectCallDescriptors(ctx);
                return preservePristineArgsSnapshotMetadata(code, ctx);
            }
            throw e;
        } catch (InterpreterFallbackException e) {
            // InterpreterFallbackException already carries the InterpretedCode
            if (SHOW_FALLBACK) {
                System.err.println(fallbackDiagnostic(ctx, ast, e));
            }
            discardUninstalledDirectCallDescriptors(ctx);
            return preservePristineArgsSnapshotMetadata(e.interpretedCode, ctx);
        } catch (RuntimeException e) {
            if (USE_INTERPRETER_FALLBACK && needsInterpreterFallback(e)) {
                if (SHOW_FALLBACK) {
                    System.err.println(fallbackDiagnostic(ctx, ast, e));
                }
                RuntimeCode code = compileToInterpreter(ast, ctx, useTryCatch);
                discardUninstalledDirectCallDescriptors(ctx);
                return preservePristineArgsSnapshotMetadata(code, ctx);
            }
            throw e;
        }
    }

    /** Describe the compilation unit and actual exception responsible for fallback. */
    public static String fallbackDiagnostic(EmitterContext ctx, Node ast, Throwable failure) {
        Object name = ast == null ? null : ast.getAnnotation("compiledSubroutineName");
        if (name == null && ast instanceof SubroutineNode subroutine) name = subroutine.name;
        String unit = name instanceof String s && !s.isEmpty()
                ? "subroutine " + s : "anonymous subroutine";
        String file = ctx != null && ctx.compilerOptions != null
                && ctx.compilerOptions.fileName != null
                ? ctx.compilerOptions.fileName : "<unknown>";
        int line = -1;
        if (ctx != null && ctx.errorUtil != null && ast != null) {
            try {
                line = ctx.errorUtil.getSourceLocationAccurate(ast.getIndex()).lineNumber();
            } catch (RuntimeException ignored) {
                // Diagnostic output must not prevent interpreter fallback.
            }
        }
        Throwable cause = failure.getCause() != null && failure instanceof InterpreterFallbackException
                ? failure.getCause() : failure;
        String detail = cause.getClass().getSimpleName();
        if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
            detail += ": " + cause.getMessage().split("\\R", 2)[0];
        }
        return "Note: Interpreter fallback for " + unit + " at " + file + ":" + line
                + " due to " + detail;
    }

    private static <T extends RuntimeCode> T preservePristineArgsSnapshotMetadata(
            T code, EmitterContext ctx) {
        code.setPristineArgsSnapshotRequired(
                ctx.javaClassInfo.pristineArgsSnapshotRequired);
        return code;
    }

    /**
     * Wrap a compiled Class<?> as CompiledCode.
     * <p>
     * This performs the same reflection steps that SubroutineParser.java currently does:
     * 1. Get constructor
     * 2. Create instance (codeObject)
     * 3. Get MethodHandle for apply method
     * 4. Set __SUB__ field
     * 5. Return CompiledCode wrapper
     *
     * @param generatedClass The compiled JVM class
     * @param ctx            The compiler context
     * @param ast            Body root node (for {@code B::CV->START} source line)
     * @return CompiledCode wrapping the compiled class
     */
    private static CompiledCode wrapAsCompiledCode(Class<?> generatedClass, EmitterContext ctx, Node ast) {
        try {
            // Get the constructor (may have parameters for captured variables)
            String[] env = (ctx.capturedEnv != null) ? ctx.capturedEnv : ctx.symbolTable.getVariableNames();

            // Build parameter types for constructor
            Class<?>[] parameterTypes = new Class<?>[Math.max(0, env.length - skipVariables)];
            for (int i = skipVariables; i < env.length; i++) {
                String descriptor = getVariableDescriptor(env[i]);
                String className = descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
                parameterTypes[i - skipVariables] = Class.forName(className);
            }

            Constructor<?> constructor = generatedClass.getConstructor(parameterTypes);

            // For now, we don't instantiate - that happens later when captured vars are available
            // This is used for the factory pattern where the caller provides the parameters
            // So we return a CompiledCode with null codeObject and null methodHandle
            // The caller will instantiate it with the captured variables

            // Actually, let's check if there are NO captured variables, then we can instantiate now
            Object codeObject = null;
            java.lang.invoke.MethodHandle methodHandle = null;

            if (parameterTypes.length == 0) {
                // No captured variables, can instantiate now
                codeObject = constructor.newInstance();

                // Get MethodHandle for apply method
                methodHandle = RuntimeCode.lookup.findVirtual(
                        generatedClass, "apply", RuntimeCode.methodType
                );

                // Set __SUB__ field
                java.lang.reflect.Field field = generatedClass.getDeclaredField("__SUB__");
                RuntimeScalar selfRef = new RuntimeScalar();
                selfRef.type = RuntimeScalarType.CODE;
                // Note: ctx doesn't have prototype field, it's set separately by caller
                CompiledCode cc = new CompiledCode(methodHandle, codeObject, null, generatedClass, ctx);
                applyCvStartFromAst(ctx, ast, cc);
                selfRef.value = cc;
                field.set(codeObject, selfRef);

                return cc;
            } else {
                // Has captured variables - caller must instantiate later
                // Return a CompiledCode with null codeObject/methodHandle
                // The caller will fill these in via reflection (see SubroutineParser pattern)
                CompiledCode cc = new CompiledCode(null, null, null, generatedClass, ctx);
                applyCvStartFromAst(ctx, ast, cc);
                return cc;
            }

        } catch (VerifyError ve) {
            // VerifyError at this point means deferred verification failed during
            // constructor.newInstance() for classes with no captured variables.
            // Propagate as-is so createRuntimeCode() catch at line 1583 can handle it.
            throw ve;
        } catch (Exception e) {
            throw new PerlCompilerException(
                    "Failed to wrap compiled class: " + e.getMessage());
        }
    }

    private static void applyCvStartFromAst(EmitterContext ctx, Node ast, RuntimeCode target) {
        if (target == null || ctx == null) {
            return;
        }
        String cvFile = "-e";
        if (ctx.compilerOptions != null && ctx.compilerOptions.fileName != null) {
            cvFile = ctx.compilerOptions.fileName;
        }
        int cvLine = 0;
        if (ctx.errorUtil != null && ast != null) {
            ErrorMessageUtil.SourceLocation loc = ctx.errorUtil.getSourceLocationAccurate(ast.getIndex());
            cvLine = loc.lineNumber();
            if (loc.fileName() != null && !loc.fileName().isEmpty()) {
                cvFile = loc.fileName();
            }
        }
        target.cvStartFile = cvFile;
        target.cvStartLine = cvLine;
    }

    /**
     * Compile AST to interpreter bytecode.
     * <p>
     * This is the fallback path when JVM bytecode generation hits the 65535 byte limit.
     * The interpreter has no size limits because it doesn't generate JVM bytecode.
     *
     * @param ast         The AST to compile
     * @param ctx         The compiler context
     * @param useTryCatch Whether to use try-catch (for eval)
     * @return InterpretedCode ready to execute
     */
    private static boolean needsInterpreterFallback(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ClassFormatError || t instanceof VerifyError) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null && (
                    msg.contains("ASM frame computation failed") ||
                            msg.contains("requires interpreter fallback") ||
                            msg.contains("Too many arguments in method signature") ||
                            msg.contains("Unexpected runtime error during bytecode generation") ||
                            msg.contains("dstFrame"))) {
                return true;
            }
        }
        return false;
    }

    private static String getRootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) root = root.getCause();
        String msg = root.getMessage();
        return msg != null ? msg.split("\n")[0] : e.getClass().getSimpleName();
    }

    public static InterpretedCode compileToInterpreter(
            Node ast, EmitterContext ctx, boolean useTryCatch) {

        // Create bytecode compiler
        BytecodeCompiler compiler =
                new BytecodeCompiler(
                        ctx.errorUtil.getFileName(),
                        1,  // line number
                        ctx.errorUtil
                );

        // Compile AST to interpreter bytecode (pass ctx for package context and closure detection)
        // A JVM eval BLOCK owns its catcher in the generated method. Preserve
        // that boundary when only its body falls back to the interpreter.
        Node interpreterAst = useTryCatch
                ? new SubroutineNode(null, null, null, ast, true, ast.getIndex())
                : ast;
        InterpretedCode code = compiler.compile(interpreterAst, ctx);
        code.cvOptree = org.perlonjava.frontend.analysis.CvOptree.fromBody(ast, ctx.errorUtil);
        code.isEvalBlock = useTryCatch;

        if (ctx.compilerOptions.disassembleEnabled) {
            System.out.println(Disassemble.disassemble(code));
        }

        // Handle captured variables if needed (for closures)
        if (ctx.capturedEnv != null && ctx.capturedEnv.length > skipVariables) {
            // Extract captured variables from context
            // Note: This is a simplified version - full implementation would need to
            // access the actual RuntimeBase objects from the symbol table
            RuntimeBase[] capturedVars =
                    new RuntimeBase[ctx.capturedEnv.length - skipVariables];

            // For now, initialize with undef (actual values will be set by caller)
            for (int i = 0; i < capturedVars.length; i++) {
                capturedVars[i] = new RuntimeScalar();
            }

            code = code.withCapturedVars(capturedVars);
        }

        // Note: prototype will be set by caller if needed
        // code.prototype is set via RuntimeCode fields

        return code;
    }

    public static void debugInspectClass(Class<?> generatedClass) {
        System.out.println("Class Information for: " + generatedClass.getName());
        System.out.println("===========================================");

        // Print superclass
        System.out.println("\nSuperclass:");
        System.out.println(generatedClass.getSuperclass().getName());

        // Print implemented interfaces
        System.out.println("\nImplemented Interfaces:");
        for (Class<?> iface : generatedClass.getInterfaces()) {
            System.out.println(iface.getName());
        }

        // Print fields
        System.out.println("\nFields:");
        for (Field field : generatedClass.getDeclaredFields()) {
            // Get modifiers (public, private, etc)
            String modifiers = Modifier.toString(field.getModifiers());

            System.out.printf("%s %s %s%n",
                    modifiers,
                    field.getType().getName(),
                    field.getName()
            );

            // Print annotations if any
            for (Annotation annotation : field.getAnnotations()) {
                System.out.println("  @" + annotation.annotationType().getSimpleName());
            }
        }

        // Print constructors
        System.out.println("\nConstructors:");
        for (Constructor<?> constructor : generatedClass.getDeclaredConstructors()) {
            System.out.println(Modifier.toString(constructor.getModifiers()) + " " +
                    generatedClass.getSimpleName() + "(");

            // Print parameter types
            Parameter[] params = constructor.getParameters();
            for (int i = 0; i < params.length; i++) {
                System.out.println("  " + params[i].getType().getName() + " " + params[i].getName() +
                        (i < params.length - 1 ? "," : ""));
            }
            System.out.println(")");
        }

        // Print methods
        System.out.println("\nMethods:");
        for (Method method : generatedClass.getDeclaredMethods()) {
            // Get modifiers
            String modifiers = Modifier.toString(method.getModifiers());

            // Get return type
            String returnType = method.getReturnType().getName();

            System.out.printf("%s %s %s(%n",
                    modifiers,
                    returnType,
                    method.getName()
            );

            // Print parameters
            Parameter[] params = method.getParameters();
            for (int i = 0; i < params.length; i++) {
                System.out.println("  " + params[i].getType().getName() + " " + params[i].getName() +
                        (i < params.length - 1 ? "," : ""));
            }
            System.out.println(")");

            // Print annotations if any
            for (Annotation annotation : method.getAnnotations()) {
                System.out.println("  @" + annotation.annotationType().getSimpleName());
            }
        }
    }

    /**
     * Pre-applies CompilerFlagNodes to the symbol table so that warning flags
     * (including FATAL and disabled) are captured in WARNING_BITS.
     * This scans the AST for CompilerFlagNode nodes at the top level and applies them.
     */
    private static void applyCompilerFlagNodes(EmitterContext ctx, Node ast) {
        if (ast instanceof BlockNode) {
            BlockNode block = (BlockNode) ast;
            for (Node stmt : block.elements) {
                if (stmt instanceof CompilerFlagNode) {
                    CompilerFlagNode node = (CompilerFlagNode) stmt;
                    ScopedSymbolTable currentScope = ctx.symbolTable;
                    
                    // Only apply warning flags for WARNING_BITS capture
                    // Do NOT apply feature flags or strict options here - they must be
                    // applied in order during code emission to maintain lexical scoping
                    currentScope.warningFlagsStack.pop();
                    currentScope.warningFlagsStack.push((java.util.BitSet) node.getWarningFlags().clone());
                    
                    // Apply fatal warning flags
                    currentScope.warningFatalStack.pop();
                    currentScope.warningFatalStack.push((java.util.BitSet) node.getWarningFatalFlags().clone());
                    
                    // Apply disabled warning flags
                    currentScope.warningDisabledStack.pop();
                    currentScope.warningDisabledStack.push((java.util.BitSet) node.getWarningDisabledFlags().clone());
                    currentScope.invalidateWarningBitsCache();
                }
            }
        }
    }

    /**
     * Emits bytecode to increment RuntimeCode.evalDepth (for $^S support).
     * Stack effect: net 0 (pushes 2, pops 2).
     */
    private static void emitEvalDepthIncrement(MethodVisitor mv) {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "incrementEvalDepth", "()V", false);
    }

    /**
     * Emits bytecode to decrement RuntimeCode.evalDepth (for $^S support).
     * Stack effect: net 0 (pushes 2, pops 2).
     */
    private static void emitEvalDepthDecrement(MethodVisitor mv) {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "decrementEvalDepth", "()V", false);
    }

    private static void emitEvalMethodInvocantCleanup(
            MethodVisitor mv, int executionStateSlot,
            int argumentDepthSlot, int methodInvocantDepthSlot) {
        mv.visitVarInsn(Opcodes.ALOAD, executionStateSlot);
        mv.visitVarInsn(Opcodes.ILOAD, argumentDepthSlot);
        mv.visitVarInsn(Opcodes.ILOAD, methodInvocantDepthSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "unwindEvalMethodInvocantHolds",
                "(Lorg/perlonjava/runtime/runtimetypes/ExecutionRuntimeState;II)V", false);
    }
}
