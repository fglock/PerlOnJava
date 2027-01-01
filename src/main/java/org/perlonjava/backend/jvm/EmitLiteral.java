package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;

import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.analysis.LValueVisitor;
import org.perlonjava.frontend.analysis.ReturnTypeVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.*;

import java.math.BigInteger;

import static org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_SUBS;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8;
import static org.perlonjava.runtime.runtimetypes.ScalarUtils.isInteger;

/**
 * Handles bytecode generation for literal values in the Perl-to-Java compiler.
 *
 * <p>This class provides static methods to emit JVM bytecode for various Perl literal types
 * including strings, numbers, arrays, hashes, lists, and bareword identifiers. It handles
 * context-sensitive code generation, optimizing for void, scalar, and list contexts.</p>
 *
 * <p>Key features:</p>
 * <ul>
 *   <li>Context-aware code generation (void, scalar, list)</li>
 *   <li>Optimized bytecode for void context to avoid unnecessary object creation</li>
 *   <li>Support for boxed and unboxed numeric values</li>
 *   <li>Proper handling of Perl's context propagation rules</li>
 *   <li>Type-specific optimizations using direct method calls instead of interface dispatch</li>
 * </ul>
 *
 * @see EmitterVisitor
 * @see RuntimeContextType
 */
public class EmitLiteral {

    /**
     * Emits bytecode for a Perl array literal (e.g., [1, 2, 3]).
     *
     * <p>Array literals in Perl always evaluate their elements in LIST context,
     * regardless of the context in which the array literal itself appears.
     * This method handles the following contexts:</p>
     * <ul>
     *   <li>VOID: Elements are evaluated for side effects only, no array is created</li>
     *   <li>SCALAR/LIST: A RuntimeArray is created and populated, then converted to a reference</li>
     * </ul>
     *
     * @param emitterVisitor The visitor context for emitting bytecode
     * @param node           The ArrayLiteralNode representing the array literal in the AST
     */
    public static void emitArrayLiteral(EmitterVisitor emitterVisitor, ArrayLiteralNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(ArrayLiteralNode) in context " + emitterVisitor.ctx.contextType);
        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Perl semantics: array literal elements are always evaluated in LIST context
        EmitterVisitor elementContext = emitterVisitor.with(RuntimeContextType.LIST);

        // Optimization: In VOID context, evaluate elements for side effects only
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            for (Node element : node.elements) {
                element.accept(elementContext);
                // Pop the list result since we don't need it
                mv.visitInsn(Opcodes.POP);
            }
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(ArrayLiteralNode) end");
            return;
        }

        // Suppress MortalList.flush() during anon-array-literal construction.
        //
        // Without this guard, an inner expression in a later element (e.g.
        // `bless {...}` returning a new scalar through setLargeRefCounted)
        // can trigger a mid-construction flush that DESTROYs an already-added
        // element whose refCount hasn't yet been finalised by
        // createReferenceWithTrackedElements. Repro: `[ Foo->new(1), Foo->new(2) ]`
        // prematurely destroying Foo-1 while building Foo-2. This manifests in
        // Template-Toolkit t/chomp.t / t/directive.t as
        // "Can't call method clone on undef".
        //
        // Strategy: wrap the whole literal-build in suppressFlush(true), then
        // after createReferenceWithTrackedElements has pinned each element's
        // refCount via container-store accounting, restore the previous
        // suppressFlush state and flush any deferred decrements that
        // accumulated during the build. c8f669b14 tried to solve this by
        // per-element incref; we prefer the suppress-then-flush envelope
        // because it keeps refcount accounting symmetric — see the long
        // note on RuntimeScalar.addToArray for why per-element incref had
        // DBIC TxnScopeGuard regressions.
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/MortalList",
                "suppressFlushAtCurrentMark", "()I", false);
        int wasFlushingSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        mv.visitVarInsn(Opcodes.ISTORE, wasFlushingSlot);
        int arrayLiteralThrowableSlot = emitterVisitor.ctx.symbolTable.allocateLocalVariable();
        Label arrayLiteralTryStart = new Label();
        Label arrayLiteralTryEnd = new Label();
        Label arrayLiteralCatch = new Label();
        Label arrayLiteralDone = new Label();
        mv.visitLabel(arrayLiteralTryStart);
        final int arrayLiteralRangeOuter = emitterVisitor.ctx.javaClassInfo.enterProtectedRange();

        // Create a new RuntimeArray instance
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeArray");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeArray", "<init>", "()V", false);
        // Stack: [RuntimeArray]

        JavaClassInfo.SpillRef arrayRef = emitterVisitor.ctx.javaClassInfo.acquireSpillRefOrAllocate(emitterVisitor.ctx.symbolTable);
        emitterVisitor.ctx.javaClassInfo.storeSpillRef(mv, arrayRef);
        // Stack: []

        // Populate the array with elements
        for (Node element : node.elements) {
            // Generate code for the element in LIST context
            element.accept(elementContext);
            JavaClassInfo.SpillRef elementRef = emitterVisitor.ctx.javaClassInfo.acquireSpillRefOrAllocate(emitterVisitor.ctx.symbolTable);
            emitterVisitor.ctx.javaClassInfo.storeSpillRef(mv, elementRef);

            emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, arrayRef);
            emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, elementRef);
            emitterVisitor.ctx.javaClassInfo.releaseSpillRef(elementRef);

            // Add the element to the array
            addElementToArray(mv, element);
            // Stack: []
        }

        emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, arrayRef);
        emitterVisitor.ctx.javaClassInfo.releaseSpillRef(arrayRef);

        // Convert the array to a reference (array literals produce references)
        // Use createReferenceWithTrackedElements to increment refCounts for elements,
        // preventing premature destruction of referents stored in anonymous arrays.
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeBase",
                "createReferenceWithTrackedElements", "()Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/MortalList",
                "anonymousLiteral",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        // Stack: [RuntimeScalar]  (the array reference we'll return)
        emitterVisitor.ctx.javaClassInfo.exitProtectedRange(arrayLiteralRangeOuter);
        mv.visitLabel(arrayLiteralTryEnd);

        // Restore previous suppressFlush state. We deliberately do NOT call
        // MortalList.flush() here: doing so would drain the entire pending
        // list including outer-scope mortals that should survive to the
        // statement boundary (matches Perl's FREETMPS-at-nextstate model).
        //
        // The statement-boundary `MortalList.flushAboveMark()` emitted by
        // EmitBlock at every statement separator handles drainage at the
        // right time:
        //   - DBIC: `bless { ... }, "Schema"` mortal lives until end of
        //     `my $schema = ...;` — flushAboveMark fires after $schema
        //     captures the ref, so schema stays alive.
        //   - sort/grep/postfixderef leak tests: comparator/block
        //     temporaries also flush at statement boundary, matching
        //     real Perl semantics.
        //
        // History: an earlier `flush()` here drained sibling mortals
        // mid-statement and broke DBIC; a `pushMark`+`popAndFlush`
        // attempt also broke DBIC because it *removed* above-mark
        // entries before statement-end could see them. Letting the
        // existing statement-boundary mechanism do its job is the
        // simplest correct answer.
        mv.visitVarInsn(Opcodes.ILOAD, wasFlushingSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/MortalList",
                "restoreFlushSuppression", "(I)V", false);
        mv.visitJumpInsn(Opcodes.GOTO, arrayLiteralDone);

        // If evaluating an element throws, abandon this literal's suppression
        // scope before an enclosing eval or Perl try handler sees the exception.
        mv.visitLabel(arrayLiteralCatch);
        mv.visitVarInsn(Opcodes.ASTORE, arrayLiteralThrowableSlot);
        mv.visitVarInsn(Opcodes.ILOAD, wasFlushingSlot);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/MortalList",
                "restoreFlushSuppression", "(I)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, arrayLiteralThrowableSlot);
        mv.visitInsn(Opcodes.ATHROW);

        mv.visitLabel(arrayLiteralDone);
        // Register after nested handlers emitted by array elements so inner
        // eval/try blocks retain their normal chance to catch exceptions first.
        mv.visitTryCatchBlock(arrayLiteralTryStart, arrayLiteralTryEnd,
                arrayLiteralCatch, "java/lang/Throwable");

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(ArrayLiteralNode) end");
    }

    /**
     * Emits bytecode for a Perl hash literal (e.g., {a => 1, b => 2}).
     *
     * <p>Hash literals in Perl always evaluate their elements in LIST context,
     * similar to array literals. The elements are collected into a list which
     * is then used to construct the hash.</p>
     *
     * <p>Context handling:</p>
     * <ul>
     *   <li>VOID: Elements are evaluated for side effects only, no hash is created</li>
     *   <li>SCALAR/LIST: Elements are collected into a RuntimeList, then converted to a hash reference</li>
     * </ul>
     *
     * @param emitterVisitor The visitor context for emitting bytecode
     * @param node           The HashLiteralNode representing the hash literal in the AST
     */
    public static void emitHashLiteral(EmitterVisitor emitterVisitor, HashLiteralNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(HashLiteralNode) in context " + emitterVisitor.ctx.contextType);
        MethodVisitor mv = emitterVisitor.ctx.mv;

        // Optimization: In VOID context, evaluate elements for side effects only
        if (emitterVisitor.ctx.contextType == RuntimeContextType.VOID) {
            EmitterVisitor elementContext = emitterVisitor.with(RuntimeContextType.LIST);
            for (Node element : node.elements) {
                element.accept(elementContext);
                // Pop the list result since we don't need it
                mv.visitInsn(Opcodes.POP);
            }
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(HashLiteralNode) end");
            return;
        }

        // Create a RuntimeList from the hash elements
        // This delegates to emitList which handles the LIST context properly
        ListNode listNode = new ListNode(node.elements, node.tokenIndex);
        listNode.accept(emitterVisitor.with(RuntimeContextType.LIST));

        // Convert the list to a hash reference
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeHash",
                "createHashRef",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/MortalList",
                "anonymousLiteral",
                "(Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);

        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(HashLiteralNode) end");
    }

    /**
     * Emits bytecode for a string literal.
     *
     * <p>Handles both regular strings and v-strings (version strings).
     * The method supports both boxed (RuntimeScalar) and unboxed (Java String) contexts.</p>
     *
     * <p>Special handling:</p>
     * <ul>
     *   <li>VOID context: No code is generated</li>
     *   <li>Boxed context: Creates a RuntimeScalar object</li>
     *   <li>Unboxed context: Pushes the raw Java string</li>
     *   <li>V-strings: Sets the appropriate type flag on the RuntimeScalar</li>
     * </ul>
     *
     * @param ctx  The emission context containing method visitor and context information
     * @param node The StringNode containing the string value and metadata
     */
    public static void emitString(EmitterContext ctx, StringNode node) {
        // Skip code generation in void context
        if (ctx.contextType == RuntimeContextType.VOID) {
            return;
        }

        MethodVisitor mv = ctx.mv;

        if (!ctx.isBoxed) {
            // Unboxed context: push the string value
            emitStringValue(mv, node.value);
            return;
        }

        if (node.isVString) {
            // V-strings: no caching (they are rare)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly");
            mv.visitInsn(Opcodes.DUP);
            emitStringValue(mv, node.value);
            mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly",
                    "<init>",
                    "(Ljava/lang/String;)V",
                    false);

            // Set the Perl scalar type to VSTRING
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(RuntimeScalarType.VSTRING);
            mv.visitFieldInsn(Opcodes.PUTFIELD, "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly", "type", "I");
            if (node.vstringLiteralText != null) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn(node.vstringLiteralText);
                mv.visitFieldInsn(Opcodes.PUTFIELD,
                        "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly",
                        "vstringLiteralText", "Ljava/lang/String;");
            }
            return;
        }

        boolean asciiOnly = true;
        for (int i = 0; i < node.value.length(); i++) {
            if (node.value.charAt(i) > 127) {
                asciiOnly = false;
                break;
            }
        }

        if (!node.forceUnicodeString && (node.forceByteString || asciiOnly
                || (!ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                    && (ctx.compilerOptions == null || !ctx.compilerOptions.isUnicodeSource)))) {
            // Under `no utf8` - create an octet string, unless it contains wide characters (> 255)
            // Wide characters (like \x{100}) force the string to be UTF-8 even without `use utf8`
            boolean hasWideChars = false;
            for (int i = 0; i < node.value.length(); i++) {
                if (node.value.charAt(i) > 255) {
                    hasWideChars = true;
                    break;
                }
            }
            
            if (!hasWideChars) {
                int stringIndex = RuntimeScalarCache.getOrCreateByteStringIndex(node.value);

                if (stringIndex >= 0) {
                    emitCachedStringLiteral(ctx, node, stringIndex, true);
                    return;
                } else {
                    // String is too long for cache or null, create new object
                    mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly");
                    mv.visitInsn(Opcodes.DUP);
                    emitStringValue(mv, node.value);
                    mv.visitMethodInsn(
                            Opcodes.INVOKESPECIAL,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly",
                            "<init>",
                            "(Ljava/lang/String;)V",
                            false);

                    // Set the Perl scalar type to BYTE_STRING
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitLdcInsn(RuntimeScalarType.BYTE_STRING);
                    mv.visitFieldInsn(Opcodes.PUTFIELD, "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly", "type", "I");
                    return;
                }
            }
            // Fall through to create UTF-8 string if hasWideChars
        }

        // Use cache for regular strings
        int stringIndex = RuntimeScalarCache.getOrCreateStringIndex(node.value);

        if (stringIndex >= 0) {
            emitCachedStringLiteral(ctx, node, stringIndex, false);
        } else {
            // String is too long for cache or null, create new object
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly");
            mv.visitInsn(Opcodes.DUP);
            emitStringValue(mv, node.value);
            mv.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly",
                    "<init>",
                    "(Ljava/lang/String;)V",
                    false);
        }
    }

    private static void emitCachedStringLiteral(
            EmitterContext ctx, StringNode node, int cacheIndex, boolean byteString) {
        MethodVisitor mv = ctx.mv;
        if (ctx.javaClassInfo == null || ctx.cw == null) {
            mv.visitLdcInsn(cacheIndex);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                    byteString ? "materializeByteStringLiteral" : "materializeStringLiteral",
                    "(I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;", false);
            return;
        }
        String field = ctx.javaClassInfo.stringLiteralField(node, ctx.cw);
        String owner = ctx.javaClassInfo.javaClassName;
        String descriptor = "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;";
        Label ready = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, field, descriptor);
        mv.visitInsn(Opcodes.DUP);
        mv.visitJumpInsn(Opcodes.IFNONNULL, ready);
        mv.visitInsn(Opcodes.POP);
        mv.visitLdcInsn(cacheIndex);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                byteString ? "materializeByteStringLiteral" : "materializeStringLiteral",
                "(I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;", false);
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitInsn(Opcodes.SWAP);
        mv.visitFieldInsn(Opcodes.PUTFIELD, owner, field, descriptor);
        mv.visitLabel(ready);
    }

    /**
     * Emits the stable scalar owned by this optree for a backslash-addressed
     * string literal. Each source occurrence gets its own read-only scalar;
     * the owning CV and any enclosing anonymous-code template retain it by
     * explicit pad-constant slots.
     */
    public static void emitStringForRefToLiteral(EmitterContext ctx, StringNode node) {
        if (ctx.contextType == RuntimeContextType.VOID) {
            return;
        }
        MethodVisitor mv = ctx.mv;
        if (!ctx.isBoxed) {
            emitStringValue(mv, node.value);
            return;
        }
        if (ctx.javaClassInfo == null) {
            // Some deferred compilation contexts do not have an owning class yet.
            emitString(ctx, node);
            return;
        }

        // RuntimeScalarCache is only an interning aid for ordinary literals. A
        // backslash-addressed literal is a distinct Perl scalar identity even
        // when it is too large for that cache or represents a v-string. Build
        // that identity once while compiling and let the generated CODE retain
        // it through its explicit pad-constant owner slot.
        RuntimeScalarReadOnly constant = new RuntimeScalarReadOnly(node.value);
        if (node.isVString) {
            constant.type = RuntimeScalarType.VSTRING;
            constant.vstringLiteralText = node.vstringLiteralText;
        } else if (isByteStringLiteral(ctx, node)) {
            constant.type = RuntimeScalarType.BYTE_STRING;
        }
        int padIndex = ctx.javaClassInfo.addPadConstant(constant);
        emitPadConstantReference(ctx, padIndex);
    }

    private static boolean isByteStringLiteral(EmitterContext ctx, StringNode node) {
        if (node.forceUnicodeString) return false;
        if (!node.forceByteString) {
            boolean asciiOnly = true;
            for (int i = 0; i < node.value.length(); i++) {
                if (node.value.charAt(i) > 127) {
                    asciiOnly = false;
                    break;
                }
            }
            if (!asciiOnly && (ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                    || (ctx.compilerOptions != null && ctx.compilerOptions.isUnicodeSource))) {
                return false;
            }
        }
        for (int i = 0; i < node.value.length(); i++) {
            if (node.value.charAt(i) > 255) return false;
        }
        return true;
    }

    private static void emitPadConstantReference(EmitterContext ctx, int padIndex) {
        MethodVisitor mv = ctx.mv;
        mv.visitLdcInsn(ctx.javaClassInfo.javaClassName);
        mv.visitLdcInsn(padIndex);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                "org/perlonjava/runtime/runtimetypes/RuntimeCode",
                "getPadConstant",
                "(Ljava/lang/String;I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;",
                false);
    }

    /**
     * Emits a string value, handling large strings by breaking them into chunks.
     */
    private static void emitStringValue(MethodVisitor mv, String value) {
        // Use a conservative limit to avoid constant pool size issues
        final int MAX_STRING_LENGTH = 16000; // Conservative limit
        boolean isLargeString = value != null && value.length() > MAX_STRING_LENGTH;

        if (!isLargeString) {
            mv.visitLdcInsn(value);
            return;
        }

        // For large strings, use StringBuilder
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(value.length());
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder",
                "<init>", "(I)V", false);

        // Break string into chunks
        final int CHUNK_SIZE = 10000; // Safe chunk size
        int offset = 0;

        while (offset < value.length()) {
            int end = Math.min(offset + CHUNK_SIZE, value.length());
            String chunk = value.substring(offset, end);

            mv.visitLdcInsn(chunk);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder",
                    "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);

            offset = end;
        }

        // Convert StringBuilder to String
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder",
                "toString", "()Ljava/lang/String;", false);
    }

    /**
     * Emits bytecode for a list literal (e.g., (1, 2, 3)).
     *
     * <p>Lists in Perl have unique context propagation rules: unlike array and hash
     * literals, regular lists propagate their context to their elements. This means
     * a list in void context evaluates its elements in void context.</p>
     *
     * <p>Context handling:</p>
     * <ul>
     *   <li>VOID: Elements are evaluated in VOID context (Perl-specific behavior)</li>
     *   <li>SCALAR: Creates a RuntimeList, then converts to scalar (returns last element)</li>
     *   <li>LIST: Creates and returns a RuntimeList</li>
     * </ul>
     *
     * @param emitterVisitor The visitor context for emitting bytecode
     * @param node           The ListNode representing the list literal in the AST
     */
    public static void emitList(EmitterVisitor emitterVisitor, ListNode node) {
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(ListNode) in context " + emitterVisitor.ctx.contextType);
        MethodVisitor mv = emitterVisitor.ctx.mv;
        int contextType = emitterVisitor.ctx.contextType;

        if (node.getBooleanAnnotation("statementSequence")) {
            EmitterVisitor voidVisitor = emitterVisitor.with(RuntimeContextType.VOID);
            for (int i = 0; i < node.elements.size() - 1; i++) {
                node.elements.get(i).accept(voidVisitor);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                        "org/perlonjava/runtime/runtimetypes/MortalList",
                        "flushStatementBoundary", "()V", false);
            }
            node.elements.getLast().accept(emitterVisitor);
            return;
        }

        // In VOID context, propagate VOID to elements
        if (contextType == RuntimeContextType.VOID) {
            for (Node element : node.elements) {
                element.accept(emitterVisitor);
            }
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(ListNode) end");
            return;
        }

        // In SCALAR context, optimize by evaluating elements for side effects
        // and only keeping the last element's value
        if (contextType == RuntimeContextType.SCALAR) {
            if (node.elements.isEmpty()) {
                // Empty list in scalar context returns undef
                EmitOperator.emitUndef(emitterVisitor.ctx.mv);
            } else {
                // Evaluate all elements except the last in void context for side effects
                EmitterVisitor voidVisitor = emitterVisitor.with(RuntimeContextType.VOID);
                for (int i = 0; i < node.elements.size() - 1; i++) {
                    Node element = node.elements.get(i);
                    element.accept(voidVisitor);
                }

                // Evaluate and keep the last element
                node.elements.getLast().accept(emitterVisitor);
                // The last element's value remains on stack as the result
            }
            if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(ListNode) end");
            return;
        }

        // LIST context: Create a new RuntimeList instance
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeList");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeList", "<init>", "()V", false);
        // Stack: [RuntimeList]

        JavaClassInfo.SpillRef listRef = emitterVisitor.ctx.javaClassInfo.acquireSpillRefOrAllocate(emitterVisitor.ctx.symbolTable);
        emitterVisitor.ctx.javaClassInfo.storeSpillRef(mv, listRef);
        // Stack: []

        // Populate the list with elements
        boolean forceListSnapshot = Boolean.TRUE.equals(node.getAnnotation("forceListSnapshot"));
        // A list containing a nested list assignment must materialize all of
        // its members before evaluating that assignment.  In particular,
        // `(@a, (@a = ...))` must retain @a's pre-assignment membership.
        boolean containsListAssignmentResult = node.elements.stream().anyMatch(element ->
                element instanceof BinaryOperatorNode assignment
                        && assignment.operator.equals("=")
                        && LValueVisitor.getContext(assignment.left) == RuntimeContextType.LIST);
        for (Node element : node.elements) {
            // Generate code for the element with an empty operand stack so non-local control flow
            // cannot leak extra operands.
            element.accept(emitterVisitor);
            JavaClassInfo.SpillRef elementRef = emitterVisitor.ctx.javaClassInfo.acquireSpillRefOrAllocate(emitterVisitor.ctx.symbolTable);
            emitterVisitor.ctx.javaClassInfo.storeSpillRef(mv, elementRef);

            emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, listRef);
            emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, elementRef);
            emitterVisitor.ctx.javaClassInfo.releaseSpillRef(elementRef);

            // Add the element to the list
            // A nested list assignment returns an aggregate whose writable
            // element cells are the outer assignment's targets. Snapshot that
            // result only; doing so for every LVALUE_LIST member would flatten
            // an empty array target in `my ($head, @tail) = @_` before
            // RuntimeList.setFromList() can assign its remaining arguments.
            boolean snapshotListAssignmentResult = element instanceof BinaryOperatorNode assignment
                    && assignment.operator.equals("=")
                    && LValueVisitor.getContext(assignment.left) == RuntimeContextType.LIST;
            // Foreach aliases its source cells, including holes.  Its source
            // is emitted in ordinary LIST context, so mark it explicitly.
            boolean snapshotForeachSource = Boolean.TRUE.equals(node.getAnnotation("foreachSource"));
            if (forceListSnapshot || containsListAssignmentResult
                    || snapshotListAssignmentResult || snapshotForeachSource) {
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RuntimeDescriptorConstants.LIST_CLASS,
                        snapshotForeachSource ? "addSnapshotWithArrayHoles"
                                : snapshotListAssignmentResult && contextType == RuntimeContextType.LVALUE_LIST
                                ? "addLvalueSnapshot" : "addSnapshot",
                        "(" + RuntimeDescriptorConstants.BASE_TYPE + ")V", false);
            } else if (contextType == RuntimeContextType.RUNTIME) {
                // A dynamic-context aggregate is scalarized by its emitter for
                // scalar callers and remains an aggregate for list callers.
                // Expand the latter here without re-evaluating the expression.
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RuntimeDescriptorConstants.LIST_CLASS,
                        emitterVisitor.ctx.javaClassInfo.isLvalueSubroutine
                                ? "addFlattenedLvalue" : "addFlattened",
                        "(" + RuntimeDescriptorConstants.BASE_TYPE + ")V", false);
            } else {
                addElementToList(mv, element, contextType);
            }
            // Stack: []
        }

        emitterVisitor.ctx.javaClassInfo.loadSpillRef(mv, listRef);
        emitterVisitor.ctx.javaClassInfo.releaseSpillRef(listRef);
        if (CompilerOptions.DEBUG_ENABLED) emitterVisitor.ctx.logDebug("visit(ListNode) end");
    }

    /**
     * Emits bytecode for a numeric literal.
     *
     * <p>Handles both integer and floating-point numbers, with support for
     * underscores as digit separators (e.g., 1_000_000). The method optimizes
     * integer handling by using a cache for common values.</p>
     *
     * <p>Optimizations:</p>
     * <ul>
     *   <li>VOID context: No code is generated</li>
     *   <li>Cached integers: Uses RuntimeScalarCache for common integer values</li>
     *   <li>Unboxed context: Pushes primitive int or double values</li>
     * </ul>
     *
     * @param ctx  The emission context containing method visitor and context information
     * @param node The NumberNode containing the numeric value as a string
     */
    public static void emitNumber(EmitterContext ctx, NumberNode node) {
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(NumberNode) in context " + ctx.contextType);

        // Skip code generation in void context
        if (ctx.contextType == RuntimeContextType.VOID) {
            return;
        }

        MethodVisitor mv = ctx.mv;
        // Remove underscores which Perl allows as digit separators
        String value = node.value.replace("_", "");
        boolean isInteger = isInteger(value);

        // Values outside the cached int range still need exact integer
        // storage, including unsigned 64-bit literals above Long.MAX_VALUE.
        boolean isLargeInteger = !isInteger && value.matches("^-?\\d+$");
        // This looks like an integer but failed Integer.parseInt
        // It must be too large for 32-bit int

        if (ctx.isBoxed) {
            // Boxed context: create a RuntimeScalar object
            if (isInteger) {
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(NumberNode) emit boxed integer");
                int integerValue = Integer.parseInt(value);
                if (ctx.javaClassInfo != null && ctx.cw != null
                        && !RuntimeScalarCache.isCachedInt(integerValue)) {
                    emitCachedIntegerLiteral(ctx, node, integerValue);
                } else {
                    // Shared cache entries cover common values. Larger literals use
                    // a generated per-code-object field to avoid allocating a scalar
                    // every time a loop evaluates the literal.
                    mv.visitLdcInsn(integerValue);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                            "org/perlonjava/runtime/runtimetypes/RuntimeScalarCache",
                            "getScalarInt",
                            "(I)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
                }
            } else if (isLargeInteger) {
                // Store large integers with precision preservation. Try long first,
                // then construct an exact BigInteger-backed scalar for UV literals.
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("visit(NumberNode) emit large integer");
                boolean fitsInLong = true;
                long longVal = 0;
                try {
                    longVal = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    fitsInLong = false;
                }
                BigInteger bigValue = fitsInLong ? null : new BigInteger(value);
                boolean fitsInUnsignedLong = bigValue != null
                        && bigValue.signum() >= 0 && bigValue.bitLength() <= 64;
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitInsn(Opcodes.DUP);
                if (fitsInLong) {
                    mv.visitLdcInsn(longVal);
                    mv.visitLdcInsn(value);
                    mv.visitMethodInsn(
                            Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "<init>", "(JLjava/lang/String;)V", false);
                } else if (fitsInUnsignedLong) {
                    mv.visitTypeInsn(Opcodes.NEW, "java/math/BigInteger");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitLdcInsn(value);
                    mv.visitMethodInsn(
                            Opcodes.INVOKESPECIAL, "java/math/BigInteger",
                            "<init>", "(Ljava/lang/String;)V", false);
                    mv.visitLdcInsn(value);
                    mv.visitMethodInsn(
                            Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "<init>", "(Ljava/math/BigInteger;Ljava/lang/String;)V", false);
                } else {
                    mv.visitLdcInsn(Double.valueOf(value));
                    mv.visitMethodInsn(
                            Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                            "<init>", "(D)V", false);
                }
            } else {
                // Create new RuntimeScalar for floating-point values
                mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalar");
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn(Double.valueOf(value));
                mv.visitLdcInsn(value);
                mv.visitMethodInsn(
                        Opcodes.INVOKESPECIAL, "org/perlonjava/runtime/runtimetypes/RuntimeScalar",
                        "<init>", "(DLjava/lang/String;)V", false);
            }
        } else {
            // Unboxed context: push primitive values
            if (isInteger) {
                mv.visitLdcInsn(Integer.parseInt(value));
            } else if (isLargeInteger) {
                // For unboxed context, convert to double (only option for primitive numeric)
                // This may lose precision for values beyond 2^53
                mv.visitLdcInsn(Double.parseDouble(value));
            } else {
                mv.visitLdcInsn(Double.parseDouble(value));
            }
        }
    }

    private static void emitCachedIntegerLiteral(
            EmitterContext ctx, NumberNode node, int integerValue) {
        MethodVisitor mv = ctx.mv;
        String field = ctx.javaClassInfo.integerLiteralField(node, ctx.cw);
        String owner = ctx.javaClassInfo.javaClassName;
        String descriptor = "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;";
        Label ready = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, field, descriptor);
        mv.visitInsn(Opcodes.DUP);
        mv.visitJumpInsn(Opcodes.IFNONNULL, ready);
        mv.visitInsn(Opcodes.POP);
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(integerValue);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly",
                "<init>", "(I)V", false);
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitInsn(Opcodes.SWAP);
        mv.visitFieldInsn(Opcodes.PUTFIELD, owner, field, descriptor);
        mv.visitLabel(ready);
    }

    /**
     * Emits a fresh read-only scalar for a numeric literal used as a reference
     * referent. Literal values are normally cached, but two occurrences of
     * {@code \1} must not create references to the same scalar.
     */
    public static void emitNumberForReference(EmitterContext ctx, NumberNode node) {
        MethodVisitor mv = ctx.mv;
        String value = node.value.replace("_", "");
        mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly");
        mv.visitInsn(Opcodes.DUP);
        if (isInteger(value)) {
            mv.visitLdcInsn(Integer.parseInt(value));
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly",
                    "<init>", "(I)V", false);
        } else {
            mv.visitLdcInsn(Double.parseDouble(value));
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly",
                    "<init>", "(D)V", false);
        }
    }

    /**
     * Emits bytecode for a bareword identifier.
     *
     * <p>Barewords in Perl are unquoted strings that can be used as string literals
     * when strict subs is not enabled. When strict subs is enabled, barewords
     * trigger a compilation error.</p>
     *
     * <p>Behavior:</p>
     * <ul>
     *   <li>VOID context: No code is generated (barewords have no side effects)</li>
     *   <li>Strict subs enabled: Throws compilation error</li>
     *   <li>Otherwise: Treats the bareword as a string literal</li>
     * </ul>
     *
     * @param visitor The emitter visitor for context
     * @param ctx     The emission context
     * @param node    The IdentifierNode containing the bareword
     * @throws PerlCompilerException if strict subs is enabled
     */
    public static void emitIdentifier(EmitterVisitor visitor, EmitterContext ctx, IdentifierNode node) {
        // Barewords ending with :: are package name constants, always allowed under strict subs
        // e.g., Tie::RefHash:: is equivalent to "Tie::RefHash"
        if (node.name.endsWith("::")) {
            if (ctx.contextType == RuntimeContextType.VOID) {
                return;
            }
            String packageName = node.name.substring(0, node.name.length() - 2);
            new StringNode(packageName, node.tokenIndex).accept(visitor);
            return;
        }

        String normalizedBarewordName = NameNormalizer.normalizeVariableName(
                node.name,
                ctx.symbolTable.getCurrentPackage());
        if (GlobalVariable.hasGlobalPseudoConstant(normalizedBarewordName)) {
            if (ctx.contextType == RuntimeContextType.VOID) {
                return;
            }
            ctx.mv.visitLdcInsn(normalizedBarewordName);
            ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                    "getGlobalVariable",
                    "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeScalar;", false);
            return;
        }

        boolean qualifiedConstant = node.name.contains("::")
                && node.name.matches(".*::[A-Z][A-Z0-9_]*");
        if (ctx.symbolTable.isStrictOptionEnabled(HINT_STRICT_SUBS) && !qualifiedConstant) {
            throw new PerlCompilerException(
                    node.tokenIndex,
                    "Bareword \"" + node.name + "\" not allowed while \"strict subs\" in use",
                    ctx.errorUtil);
        } else if (ctx.contextType == RuntimeContextType.VOID) {
            // Non-strict barewords have no side effects in void context.
            return;
        } else {
            // Treat bareword as a string literal
            new StringNode(node.name, node.tokenIndex).accept(visitor);
        }
    }

    /**
     * Adds an element to a RuntimeList with verifier-safe specialization.
     *
     * <p>List-valued expressions can cross control-flow/context boundaries that
     * widen their verifier type to RuntimeBase. Other statically known values
     * retain the specialized overloads used by hot list-construction paths.</p>
     *
     * <p>Stack transformation: [RuntimeList] [element] → [RuntimeList]</p>
     *
     * @param mv          The method visitor for bytecode generation
     * @param element     The AST node representing the element being added
     * @param contextType The context in which the list element was emitted
     */
    private static void addElementToList(MethodVisitor mv, Node element, int contextType) {
        // Stack: [RuntimeList] [element]

        String returnType = ReturnTypeVisitor.getReturnType(element);
        String methodName = "add";
        // Memoize::_wrap exposed a list-valued expression whose verifier type had
        // been widened while control-flow branches were merged. The addList base
        // entry point keeps the bytecode verifier-safe while preserving the old
        // list-flattening semantics inside RuntimeList.
        if (RuntimeDescriptorConstants.LIST_TYPE.equals(returnType)
                && contextType != RuntimeContextType.RUNTIME) {
            methodName = "addList";
            returnType = RuntimeDescriptorConstants.BASE_TYPE;
        } else if (contextType == RuntimeContextType.RUNTIME) {
            returnType = RuntimeDescriptorConstants.BASE_TYPE;
        }

        if (!RuntimeDescriptorConstants.isKnownRuntimeType(returnType)) {
            returnType = RuntimeDescriptorConstants.BASE_TYPE;
        }
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RuntimeDescriptorConstants.LIST_CLASS,
                methodName, "(" + returnType + ")V", false);
    }

    /**
     * Adds an element to a RuntimeArray with type-specific optimizations.
     *
     * <p>Similar to {@link #addElementToList}, this method uses compile-time type
     * information to generate optimized bytecode for known types, improving performance
     * by avoiding interface dispatch when possible.</p>
     *
     * <p>Stack transformation: [RuntimeArray] [element] → [RuntimeArray]</p>
     *
     * @param mv      The method visitor for bytecode generation
     * @param element The AST node representing the element being added
     */
    private static void addElementToArray(MethodVisitor mv, Node element) {
        // Use static analysis to determine the element's return type
        String returnType = ReturnTypeVisitor.getReturnType(element);

        // Generate type-specific method call for better performance
        if (RuntimeDescriptorConstants.isKnownRuntimeType(returnType)) {
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RuntimeDescriptorConstants.ARRAY_CLASS,
                    "add", "(" + returnType + ")V", false);
        } else {
            // Fall back for unknown types
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RuntimeDescriptorConstants.ARRAY_CLASS,
                    "add", "(" + RuntimeDescriptorConstants.BASE_TYPE + ")V", false);
        }
    }
}
