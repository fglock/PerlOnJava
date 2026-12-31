package org.perlonjava.backend.jvm;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.backend.bytecode.FormatExpressionCompiler;
import org.perlonjava.backend.bytecode.InterpretedCode;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.analysis.EmitterVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The EmitFormat class is responsible for handling format declarations
 * and generating the corresponding bytecode using ASM.
 */
public class EmitFormat {

    /**
     * Emits bytecode for a format declaration.
     * This creates a RuntimeFormat object and stores it in the global format table.
     *
     * @param emitterVisitor The visitor used for code emission.
     * @param node           The format node representing the format declaration.
     */
    public static void emitFormat(EmitterVisitor emitterVisitor, FormatNode node) {
        EmitterContext ctx = emitterVisitor.ctx;
        MethodVisitor mv = ctx.mv;

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("FORMAT start: " + node.formatName);

        // Always generate format bytecode, even in VOID context
        // The side effect of storing the format is important

        Map<ArgumentLine, String> executableExpressionFields =
                registerExecutableExpressions(ctx, node);

        // Create ArrayList for template lines first
        mv.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);

        // Add each template line to the list
        for (int i = 0; i < node.templateLines.size(); i++) {
            mv.visitInsn(Opcodes.DUP); // Duplicate ArrayList reference

            // Create the appropriate FormatLine object based on type
            FormatLine line = node.templateLines.get(i);
            emitFormatLine(ctx, line, line instanceof ArgumentLine argumentLine
                    ? executableExpressionFields.get(argumentLine) : null);

            // Preserve template-line provenance for runtime warnings emitted
            // while this format is written.
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(node.templateLines.get(i).sourceFileName == null
                    ? "" : node.templateLines.get(i).sourceFileName);
            mv.visitLdcInsn(node.templateLines.get(i).sourceLine);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/frontend/astnode/FormatLine", "setSourceLocation",
                    "(Ljava/lang/String;I)Lorg/perlonjava/frontend/astnode/FormatLine;", false);
            mv.visitInsn(Opcodes.POP);

            // Add to ArrayList
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "add",
                    "(Ljava/lang/Object;)Z", true);
            mv.visitInsn(Opcodes.POP); // Pop the boolean return value
        }

        // Format name is already normalized by FormatParser using NameNormalizer
        // GlobalVariable.getGlobalFormatRef(formatName)
        mv.visitLdcInsn(node.formatName);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/perlonjava/runtime/runtimetypes/GlobalVariable",
                "getGlobalFormatRef", "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeFormat;", false);

        // Duplicate the format reference for the second method call
        mv.visitInsn(Opcodes.DUP);

        // Set the template string first
        // Reconstruct template from format lines
        StringBuilder templateBuilder = new StringBuilder();
        for (FormatLine line : node.templateLines) {
            templateBuilder.append(line.content).append("\n");
        }
        String template = templateBuilder.toString();
        mv.visitLdcInsn(template);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeFormat",
                "setTemplate", "(Ljava/lang/String;)Lorg/perlonjava/runtime/runtimetypes/RuntimeFormat;", false);
        mv.visitInsn(Opcodes.POP); // Pop the result

        // Now set the compiled lines
        // Swap so we have: [formatRef, compiledLines]
        mv.visitInsn(Opcodes.SWAP);

        // Call setCompiledLines on the global format reference
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/runtime/runtimetypes/RuntimeFormat",
                "setCompiledLines", "(Ljava/util/List;)Lorg/perlonjava/runtime/runtimetypes/RuntimeFormat;", false);

        // Format argument lines are evaluated at write time, so retain their
        // declaration-scope lexical cells. The runtime eval path uses these
        // bindings for scalar, array, and hash operands (including "$h{k}"
        // interpolation, whose owning lexical is %h).
        Map<String, Integer> visible = ctx.symbolTable.getVisibleVariableRegistry();
        Map<String, Integer> captures = new LinkedHashMap<>();
        for (FormatLine line : node.templateLines) {
            if (!(line instanceof ArgumentLine argumentLine)) {
                continue;
            }
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("[$@%][A-Za-z_]\\w*").matcher(argumentLine.content);
            while (matcher.find()) {
                String name = matcher.group();
                String captureName = name;
                Integer slot = visible.get(name);
                if (slot == null && name.charAt(0) == '$') {
                    String bareName = name.substring(1);
                    slot = visible.get("%" + bareName);
                    if (slot != null) {
                        captureName = "%" + bareName;
                    } else {
                        slot = visible.get("@" + bareName);
                        if (slot != null) {
                            captureName = "@" + bareName;
                        }
                    }
                }
                if (slot != null) {
                    captures.putIfAbsent(captureName, slot);
                }
            }
        }
        if (node.getAnnotation("formatLexicalDeclarations")
                instanceof Map<?, ?> declarations) {
            for (Map.Entry<?, ?> entry : declarations.entrySet()) {
                if (entry.getKey() instanceof String name
                        && entry.getValue() instanceof OperatorNode declaration
                        && declaration.getAnnotation("jvmLexicalSlot") instanceof Integer slot) {
                    // The frontend symbol-table index may not be a JVM local
                    // slot. The declaration annotation is the backend's
                    // authoritative location for this lexical cell.
                    captures.put(name, slot);
                }
            }
        }
        for (Map.Entry<String, Integer> capture : captures.entrySet()) {
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(capture.getKey());
            mv.visitVarInsn(Opcodes.ALOAD, capture.getValue());
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                    "org/perlonjava/runtime/runtimetypes/RuntimeFormat",
                    "bindLexicalVariable",
                    "(Ljava/lang/String;Lorg/perlonjava/runtime/runtimetypes/RuntimeBase;)V", false);
        }

        // Pop the result if in void context
        if (ctx.contextType == RuntimeContextType.VOID) {
            mv.visitInsn(Opcodes.POP);
        }

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("FORMAT end: " + node.formatName);
    }

    private static Map<ArgumentLine, String> registerExecutableExpressions(
            EmitterContext ctx, FormatNode node) {
        Map<ArgumentLine, String> fields = new java.util.IdentityHashMap<>();
        for (int index = 0; index < node.templateLines.size(); index++) {
            FormatLine formatLine = node.templateLines.get(index);
            if (index == 0 || !(node.templateLines.get(index - 1) instanceof PictureLine)
                    || !(formatLine instanceof ArgumentLine argumentLine)) continue;
            java.util.List<InterpretedCode> expressions = FormatExpressionCompiler.compile(
                    argumentLine, ctx.compilerOptions == null ? "" : ctx.compilerOptions.fileName,
                    ctx.errorUtil, ctx.symbolTable, ctx);
            if (expressions.isEmpty()) continue;
            String key = ctx.javaClassInfo.javaClassName + "#format#" + argumentLine.tokenIndex;
            org.perlonjava.runtime.runtimetypes.RuntimeFormatExpressionRegistry
                    .register(key, expressions);
            fields.put(argumentLine,
                    ctx.javaClassInfo.registerFormatExpressionField(key, ctx.cw));
        }
        return fields;
    }

    /**
     * Emits bytecode to create a FormatLine object.
     * This method handles the creation of different types of format lines
     * (PictureLine, ArgumentLine, CommentLine).
     *
     * @param ctx  The emitter context.
     * @param line The format line to emit.
     */
    private static void emitFormatLine(EmitterContext ctx, FormatLine line,
                                       String executableExpressionField) {
        MethodVisitor mv = ctx.mv;

        if (line instanceof CommentLine commentLine) {
            // Create CommentLine(content, comment, tokenIndex)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/frontend/astnode/CommentLine");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(commentLine.content);
            mv.visitLdcInsn(commentLine.comment);
            mv.visitLdcInsn(commentLine.tokenIndex);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/frontend/astnode/CommentLine",
                    "<init>", "(Ljava/lang/String;Ljava/lang/String;I)V", false);

        } else if (line instanceof PictureLine pictureLine) {
            // Create PictureLine(content, fields, literalText, tokenIndex)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/frontend/astnode/PictureLine");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(pictureLine.content);

            // Create fields list
            emitFormatFieldsList(ctx, pictureLine.fields);

            mv.visitLdcInsn(pictureLine.literalText);
            mv.visitLdcInsn(pictureLine.tokenIndex);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/frontend/astnode/PictureLine",
                    "<init>", "(Ljava/lang/String;Ljava/util/List;Ljava/lang/String;I)V", false);
            if (pictureLine.deparseSource != null) {
                mv.visitLdcInsn(pictureLine.deparseSource);
                mv.visitInsn(pictureLine.deparseBytes ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/frontend/astnode/PictureLine", "withDeparseMetadata",
                        "(Ljava/lang/String;Z)Lorg/perlonjava/frontend/astnode/PictureLine;", false);
            }

        } else if (line instanceof ArgumentLine argumentLine) {
            // Create ArgumentLine(content, expressions, tokenIndex)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/frontend/astnode/ArgumentLine");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(argumentLine.content);

            // Create expressions list
            emitEmptyNodeList(ctx);

            mv.visitLdcInsn(argumentLine.tokenIndex);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/frontend/astnode/ArgumentLine",
                    "<init>", "(Ljava/lang/String;Ljava/util/List;I)V", false);
            if (argumentLine.deparseSource != null) {
                mv.visitLdcInsn(argumentLine.deparseFlags);
                mv.visitLdcInsn(argumentLine.deparseSource);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/frontend/astnode/ArgumentLine", "withDeparseMetadata",
                        "(ILjava/lang/String;)Lorg/perlonjava/frontend/astnode/ArgumentLine;", false);
            }
            if (executableExpressionField != null) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn("executableFormatExpressions");
                mv.visitFieldInsn(Opcodes.GETSTATIC, ctx.javaClassInfo.javaClassName,
                        executableExpressionField, "Ljava/util/List;");
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        "org/perlonjava/frontend/astnode/ArgumentLine", "setAnnotation",
                        "(Ljava/lang/String;Ljava/lang/Object;)V", false);
            }
            if (argumentLine.getAnnotation("unavailableLexicalVariableNames")
                    instanceof java.util.List<?> unavailableNames) {
                emitStringListAnnotation(ctx, "unavailableLexicalVariableNames",
                        unavailableNames);
            }
            if (argumentLine.getAnnotation("unavailableLexicalSubWarning") instanceof String warning) {
                mv.visitLdcInsn(warning);
                mv.visitLdcInsn((String) argumentLine.getAnnotation("unavailableLexicalSubError"));
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/perlonjava/frontend/astnode/ArgumentLine",
                        "withUnavailableLexicalSub",
                        "(Ljava/lang/String;Ljava/lang/String;)Lorg/perlonjava/frontend/astnode/ArgumentLine;", false);
            }
        }
    }

    private static void emitStringListAnnotation(EmitterContext ctx, String key,
                                                  java.util.List<?> values) {
        MethodVisitor mv = ctx.mv;
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(key);
        mv.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);
        for (Object value : values) {
            if (!(value instanceof String text)) continue;
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(text);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "add",
                    "(Ljava/lang/Object;)Z", true);
            mv.visitInsn(Opcodes.POP);
        }
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "org/perlonjava/frontend/astnode/ArgumentLine", "setAnnotation",
                "(Ljava/lang/String;Ljava/lang/Object;)V", false);
    }

    /**
     * Emits bytecode to create a list of FormatField objects.
     *
     * @param ctx    The emitter context.
     * @param fields The list of format fields to emit.
     */
    private static void emitFormatFieldsList(EmitterContext ctx, java.util.List<FormatField> fields) {
        MethodVisitor mv = ctx.mv;

        // Create ArrayList
        mv.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);

        // Add each field to the list
        for (FormatField field : fields) {
            mv.visitInsn(Opcodes.DUP); // Duplicate ArrayList reference
            emitFormatField(ctx, field);
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "add",
                    "(Ljava/lang/Object;)Z", true);
            mv.visitInsn(Opcodes.POP); // Pop boolean return value
        }
    }

    /**
     * Emits bytecode to create a FormatField object.
     *
     * @param ctx   The emitter context.
     * @param field The format field to emit.
     */
    private static void emitFormatField(EmitterContext ctx, FormatField field) {
        MethodVisitor mv = ctx.mv;

        if (field instanceof TextFormatField textField) {
            // Create TextFormatField(width, startPosition, isSpecialField, justification)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/frontend/astnode/TextFormatField");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(textField.width);
            mv.visitLdcInsn(textField.startPosition);
            mv.visitLdcInsn(textField.isSpecialField);

            // Get justification enum value
            String justificationName = textField.justification.name();
            mv.visitFieldInsn(Opcodes.GETSTATIC, "org/perlonjava/frontend/astnode/TextFormatField$Justification",
                    justificationName, "Lorg/perlonjava/frontend/astnode/TextFormatField$Justification;");

            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/frontend/astnode/TextFormatField",
                    "<init>", "(IIZLorg/perlonjava/frontend/astnode/TextFormatField$Justification;)V", false);

        } else if (field instanceof NumericFormatField numericField) {
            // Create NumericFormatField(..., zeroPad, hasDecimal)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/frontend/astnode/NumericFormatField");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(numericField.width);
            mv.visitLdcInsn(numericField.startPosition);
            mv.visitLdcInsn(numericField.isSpecialField);
            mv.visitLdcInsn(numericField.integerDigits);
            mv.visitLdcInsn(numericField.decimalPlaces);
            mv.visitLdcInsn(numericField.zeroPad);
            mv.visitLdcInsn(numericField.hasDecimal);

            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/frontend/astnode/NumericFormatField",
                    "<init>", "(IIZIIZZ)V", false);

        } else if (field instanceof MultilineFormatField multilineField) {
            // Create MultilineFormatField(width, startPosition, isSpecialField, multilineType)
            mv.visitTypeInsn(Opcodes.NEW, "org/perlonjava/frontend/astnode/MultilineFormatField");
            mv.visitInsn(Opcodes.DUP);
            mv.visitLdcInsn(multilineField.width);
            mv.visitLdcInsn(multilineField.startPosition);
            mv.visitLdcInsn(multilineField.isSpecialField);

            // Get multiline type enum value
            String typeName = multilineField.multilineType.name();
            mv.visitFieldInsn(Opcodes.GETSTATIC, "org/perlonjava/frontend/astnode/MultilineFormatField$MultilineType",
                    typeName, "Lorg/perlonjava/frontend/astnode/MultilineFormatField$MultilineType;");

            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "org/perlonjava/frontend/astnode/MultilineFormatField",
                    "<init>", "(IIZLorg/perlonjava/frontend/astnode/MultilineFormatField$MultilineType;)V", false);
        }
    }

    /**
     * Emits bytecode to create a list of Node objects.
     *
     * @param ctx   The emitter context.
     * @param nodes The list of nodes to emit.
     */
    private static void emitEmptyNodeList(EmitterContext ctx) {
        MethodVisitor mv = ctx.mv;

        // Create ArrayList
        mv.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);

        // The executable bytecode templates are attached separately. Do not
        // stringify AST nodes into fake StringNode instances here.
    }
}
