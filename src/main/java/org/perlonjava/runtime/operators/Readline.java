package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.io.ClosedIOHandle;
import org.perlonjava.runtime.io.LayeredIOHandle;

import java.nio.charset.StandardCharsets;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

public class Readline {
    /**
     * Reads a line from a file handle.
     *
     * @param fileHandle The file handle.
     * @param ctx        The context (SCALAR or LIST).
     * @return A RuntimeBase with the line(s).
     */
    public static RuntimeBase readline(RuntimeScalar fileHandle, int ctx) {
        // A TieHandle is already the filehandle wrapper.  Treating its
        // TIED_SCALAR type like an ordinary tied scalar would FETCH the tied
        // object and lose the READLINE dispatch target.
        if (fileHandle instanceof TieHandle tieHandle) {
            return TieHandle.tiedReadline(tieHandle, ctx);
        }

        // Resolving a lexical/aggregate element can retire statement-temporary
        // diagnostic state. Save the compiler-provided source spelling before
        // that resolution and attach it to the resulting IO below.
        String sourceName = RuntimeIO.getLastReadlineHandleName();
        // A tied scalar supplies the actual filehandle object through FETCH.
        // Resolve it once before either overload dispatch or IO extraction.
        fileHandle = RuntimeScalar.fetchTiedOnce(fileHandle);
        if (fileHandle == null || fileHandle.type == RuntimeScalarType.UNDEF) {
            RuntimeIO.setLastAccessedHandle(null);
        }

        // `<>` has precedence over the generic `*{}` conversion used while
        // extracting a RuntimeIO.  Calling getRuntimeIO first would wrongly
        // dispatch `*{}` (or emit an unopened-filehandle warning) for an
        // object that explicitly overloads readline.
        int blessId = RuntimeScalarType.blessedId(fileHandle);
        if (blessId < 0) {
            OverloadContext overloadCtx = OverloadContext.prepare(blessId);
            if (overloadCtx != null) {
                RuntimeList result = overloadCtx.tryOverloadList(
                        "(<>", new RuntimeArray(fileHandle), ctx);
                if (result != null) {
                    return ctx == RuntimeContextType.LIST ? result : result.getFirst();
                }
            }
        }

        if (fileHandle != null && RuntimeScalarType.isReference(fileHandle)
                && !isGlobReference(fileHandle)) {
            throw new PerlCompilerException("Not a GLOB reference");
        }

        RuntimeIO fh;
        if (fileHandle != null && fileHandle.isString()) {
            String name = NameNormalizer.normalizeVariableName(fileHandle.toString(), "main");
            if (GlobalVariable.getExistingGlobalIO(name) == null) {
                // After the ARGV glob is deleted, Perl's internal readline-
                // cleanup probe is silent and returns undef. Do not turn
                // that probe into an unopened-handle warning.
                if ("-".equals(fileHandle.toString()) || name.contains("ARGV")) {
                    return ctx == RuntimeContextType.LIST ? new RuntimeList() : scalarUndef;
                }
                WarnDie.warn(new RuntimeScalar("readline() on unopened filehandle"), new RuntimeScalar(""));
                return ctx == RuntimeContextType.LIST ? new RuntimeList() : scalarUndef;
            }
            fh = fileHandle.getRuntimeIO();
        } else {
            fh = fileHandle == null ? null : fileHandle.getRuntimeIO();
        }

        if (fh == null) {
            if (sourceName != null && (sourceName.equals("ARGV") || sourceName.endsWith("::ARGV"))) {
                return ctx == RuntimeContextType.LIST ? new RuntimeList() : scalarUndef;
            }
            // DATA exists as a special handle even in a source file that has no
            // __DATA__ section.  Perl returns undef silently in that case;
            // treating it as an ordinary unopened handle emits a spurious
            // warning for expressions such as `chop($line .= <DATA>)`.
            if (sourceName != null && (sourceName.equals("DATA") || sourceName.endsWith("::DATA"))) {
                return ctx == RuntimeContextType.LIST ? new RuntimeList() : scalarUndef;
            }

            // Perl warns and returns undef for ordinary unopened filehandles,
            // rather than dying.  The diagnostic belongs to the `unopened`
            // warning category, so it must remain silent when that category
            // is disabled (including Perl's default warning state).
            // A named bareword handle records its spelling at compile time;
            // Perl diagnoses that explicit operation even when it is reached
            // through a dynamic typeglob assignment (`*x = <y>`).
            if (sourceName != null || IOOperator.unopenedWarningsEnabled()) {
                String handleName = sourceName == null || sourceName.isEmpty()
                        ? "" : " " + sourceName;
                WarnDie.warn(new RuntimeScalar("readline() on unopened filehandle" + handleName),
                        new RuntimeScalar(""));
            }
            return ctx == RuntimeContextType.LIST ? new RuntimeList() : scalarUndef;
        }

        if (sourceName != null && (fh.getDiagnosticReadlineHandleName() == null
                || !(fh.getDiagnosticReadlineHandleName().contains("[")
                || fh.getDiagnosticReadlineHandleName().contains("{")))) {
            fh.setDiagnosticReadlineHandleName(sourceName);
        }
        if (!(fh instanceof TieHandle)
                && (fh.ioHandle == null
                || (fh.ioHandle instanceof ClosedIOHandle && fh.directoryIO == null))) {
            // A qualified ARGV glob is an ordinary handle, but Perl's probe
            // for it after the global ARGV machinery has been detached is
            // silent rather than an unopened-handle diagnostic.
            if (sourceName != null && sourceName.endsWith("::ARGV")) {
                return ctx == RuntimeContextType.LIST ? new RuntimeList() : scalarUndef;
            }
            if (sourceName != null || IOOperator.unopenedWarningsEnabled()) {
                String handleName = sourceName == null || sourceName.isEmpty()
                        ? "" : " " + sourceName;
                WarnDie.warn(new RuntimeScalar("readline() on unopened filehandle" + handleName),
                        new RuntimeScalar(""));
            }
            return ctx == RuntimeContextType.LIST ? new RuntimeList() : scalarUndef;
        }
        // Perl's delayed warn/die filehandle context follows a scalar readline.
        // A list read is consumed as a scoped aggregate and must not leave
        // context after its lexical handle is released.
        RuntimeIO.setLastReadlineHandle(
                ctx == RuntimeContextType.LIST ? null : fh);
        RuntimeIO.setLastAccessedHandle(fh);

        if (fh instanceof TieHandle tieHandle) {
            return TieHandle.tiedReadline(tieHandle, ctx);
        }

        if (ctx == RuntimeContextType.LIST) {
            // Handle LIST context
            RuntimeList lines = new RuntimeList();
            RuntimeScalar line;
            while ((line = readline(fh)).type != RuntimeScalarType.UNDEF) {
                lines.elements.add(line);
            }
            RuntimeIO.setLastReadlineHandle(null);
            return lines;
        } else {
            // Handle SCALAR context (original behavior)
            return readline(fh);
        }
    }

    private static boolean isGlobReference(RuntimeScalar scalar) {
        if (scalar.type == RuntimeScalarType.GLOBREFERENCE) {
            return true;
        }
        if (scalar.type != RuntimeScalarType.REFERENCE
                || !(scalar.value instanceof RuntimeScalar referent)) {
            return false;
        }
        return referent.type == RuntimeScalarType.GLOB
                || referent.type == RuntimeScalarType.GLOBREFERENCE;
    }

    public static RuntimeScalar readline(RuntimeIO runtimeIO) {
        // Flush stdout and stderr before reading, in case we are displaying a prompt
        RuntimeIO.flushFileHandles();

        // A filehandle opened on a directory is distinct from a dirhandle.
        // Perl's readline reports EISDIR and returns undef in either record
        // separator mode; it must not attempt to read the closed file stream.
        if (runtimeIO.directoryIO != null) {
            getGlobalVariable("main::!").set(21); // EISDIR
            return externalUndef();
        }

        // Check if the IO object is set up for reading
        // Set this as the last accessed handle for $. (INPUT_LINE_NUMBER) special variable
        RuntimeIO.setLastAccessedHandle(runtimeIO);
        RuntimeIO.setLastReadlineHandle(runtimeIO);

        // Get the input record separator (equivalent to Perl's $/)
        RuntimeScalar rsScalar = getGlobalVariable("main::/");

        // Check if we're dealing with an InputRecordSeparator instance
        InputRecordSeparator rs = null;
        if (rsScalar instanceof InputRecordSeparator) {
            rs = (InputRecordSeparator) rsScalar;
        }

        // Handle different modes of $/
        boolean isSlurp = (rs != null && rs.isSlurpMode()) ||
                (rs == null && rsScalar.type == RuntimeScalarType.UNDEF);
        if (isSlurp) {
            // Match Perl's semantics: a slurp call on a fresh handle returns
            // the file contents (possibly the empty string) even if the
            // handle is positioned at EOF; the next call returns undef.
            if (runtimeIO.eof().getBoolean() && runtimeIO.slurpReadAttempted) {
                return externalUndef();
            }
            StringBuilder content = new StringBuilder();
            boolean isByteData = true;
            RuntimeScalar chunk;
            while (true) {
                chunk = runtimeIO.ioHandle.read(8192);
                String chunkStr = chunk.toString();
                if (chunkStr.isEmpty()) {
                    if (getGlobalVariable("main::!").getInt() == 21) return externalUndef();
                    break;
                }
                if (chunk.type != RuntimeScalarType.BYTE_STRING) isByteData = false;
                content.append(chunkStr);
            }

            // In Perl 5, slurp mode increments $. by 1 (not per line)
            runtimeIO.currentLineNumber++;
            runtimeIO.slurpReadAttempted = true;
            RuntimeScalar result = new RuntimeScalar(content.toString());
            if (isByteData) {
                result.type = RuntimeScalarType.BYTE_STRING;
            }
            return finishInputRecord(runtimeIO, result.taintFromExternalInput());
        }

        if (rs != null && rs.isParagraphMode()) {
            // Handle paragraph mode when $/ = ''
            return readParagraphMode(runtimeIO);
        }

        int recordLength = rs != null && rs.isRecordLengthMode()
                ? rs.getRecordLength()
                : recordLengthFromLocalizedSeparator(rsScalar);
        if (recordLength > 0) {
            // Handle record length mode when $/ = \N
            return readFixedLength(runtimeIO, recordLength);
        }

        // Handle normal string separator mode
        try {
            if (runtimeIO.ioHandle == null) {
                throw new PerlCompilerException("readline is not supported for output streams");
            }
            String sep = rsScalar.toString();

            if (sep.isEmpty()) {
                // Handle paragraph mode when $/ = '' (fallback if not InputRecordSeparator)
                return readParagraphMode(runtimeIO);
            }

            // Handle multi-character or single character separators
            if (sep.length() == 1) {
                // Single character separator (optimized path)
                return readUntilCharacter(runtimeIO, sep.charAt(0));
            } else {
                // Multi-character separator
                return readUntilString(runtimeIO, sep);
            }
        } catch (RuntimeException e) {
            // Java NIO reports a write-only handle as NonReadableChannelException;
            // Perl readline returns undef and records the failed read instead of
            // leaking the Java exception to the script.
            getGlobalVariable("main::!").set("Filehandle opened only for output");
            runtimeIO.markError();
            return externalUndef();
        }
    }

    /**
     * A dynamically localized special variable is represented by the saved
     * global binding rather than by the original InputRecordSeparator
     * subclass. Preserve Perl's $/ = \N mode across that representation
     * change.
     */
    private static int recordLengthFromLocalizedSeparator(RuntimeScalar separator) {
        if (separator.type != RuntimeScalarType.REFERENCE
                || !(separator.value instanceof RuntimeScalar referenced)) {
            return -1;
        }
        if (referenced.type == RuntimeScalarType.INTEGER) {
            return referenced.getInt();
        }
        if (referenced.type == RuntimeScalarType.STRING
                || referenced.type == RuntimeScalarType.BYTE_STRING) {
            try {
                return Integer.parseInt(referenced.toString());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    private static RuntimeScalar readParagraphMode(RuntimeIO runtimeIO) {
        boolean isByteMode = runtimeIO.isByteMode();
        StringBuilder paragraph = new StringBuilder();
        boolean inParagraph = false;
        boolean lastWasNewline = false;

        String readChar;
        while (!(readChar = runtimeIO.ioHandle.read(1).toString()).isEmpty()) {
            char c = readChar.charAt(0);

            if (c == '\n') {
                if (!inParagraph) {
                    // Skip leading newlines
                    continue;
                }
                paragraph.append(c);
                if (lastWasNewline) {
                    // Found blank line (two consecutive newlines) - end of paragraph
                    break;
                }
                lastWasNewline = true;
            } else {
                inParagraph = true;
                lastWasNewline = false;
                paragraph.append(c);
            }
        }

        // Return undef if we've reached EOF and no characters were read (excluding skipped newlines)
        if (!inParagraph && runtimeIO.eof().getBoolean()) {
            return externalUndef();
        }

        // Increment the line number counter once per paragraph read.
        // In Perl 5, $. counts paragraphs (not lines) in paragraph mode.
        if (inParagraph) {
            runtimeIO.currentLineNumber++;
        }

        RuntimeScalar result = new RuntimeScalar(paragraph.toString());
        if (isByteMode) {
            result.type = RuntimeScalarType.BYTE_STRING;
        }
        return finishInputRecord(runtimeIO, result.taintFromExternalInput());
    }

    private static RuntimeScalar readFixedLength(RuntimeIO runtimeIO, int length) {
        boolean isByteMode = runtimeIO.isByteMode();
        StringBuilder result = new StringBuilder();

        for (int i = 0; i < length; i++) {
            String readChar = runtimeIO.ioHandle.read(1).toString();
            if (readChar.isEmpty()) {
                break; // EOF reached
            }
            result.append(readChar.charAt(0));
        }

        // Return undef if we've reached EOF and no characters were read
        if (result.length() == 0 && runtimeIO.eof().getBoolean()) {
            return externalUndef();
        }

        // Don't increment line numbers for fixed-length reads
        // (this matches Perl behavior for record-length mode)
        runtimeIO.currentChunkNumber++;

        RuntimeScalar rslt = new RuntimeScalar(result.toString());
        if (isByteMode) {
            rslt.type = RuntimeScalarType.BYTE_STRING;
        }
        return finishInputRecord(runtimeIO, rslt.taintFromExternalInput());
    }

    private static RuntimeScalar readUntilCharacter(RuntimeIO runtimeIO, char separator) {
        boolean isByteMode = runtimeIO.isByteMode();
        RuntimeScalar line = runtimeIO.ioHandle.readUntilCharacter(separator);

        // Increment the line number counter if a line was read
        if (!line.toString().isEmpty()) {
            runtimeIO.currentLineNumber++;
        }

        // Return undef if we've reached EOF and no characters were read
        if (line.toString().isEmpty() && (runtimeIO.eof().getBoolean()
                || getGlobalVariable("main::!").getInt() == 21)) {
            return externalUndef();
        }

        RuntimeScalar result = line;
        if (isByteMode) {
            result.type = RuntimeScalarType.BYTE_STRING;
        }
        return finishInputRecord(runtimeIO, result.taintFromExternalInput());
    }

    private static RuntimeScalar readUntilString(RuntimeIO runtimeIO, String separator) {
        boolean isByteMode = runtimeIO.isByteMode();
        StringBuilder line = new StringBuilder();
        StringBuilder buffer = new StringBuilder();

        String readChar;
        while (!(readChar = runtimeIO.ioHandle.read(1).toString()).isEmpty()) {
            char c = readChar.charAt(0);
            line.append(c);
            buffer.append(c);

            // Keep only the last separator.length() characters in buffer
            if (buffer.length() > separator.length()) {
                buffer.deleteCharAt(0);
            }

            // Check if buffer ends with separator
            if (buffer.toString().equals(separator)) {
                break;
            }
        }

        // Increment the line number counter once per record read.
        // In Perl, $. counts records (not newlines) regardless of the value of $/.
        if (!line.isEmpty()) {
            runtimeIO.currentLineNumber++;
        }

        // Return undef if we've reached EOF and no characters were read
        if (line.isEmpty() && runtimeIO.eof().getBoolean()) {
            return externalUndef();
        }

        RuntimeScalar result = new RuntimeScalar(line.toString());
        if (isByteMode) {
            result.type = RuntimeScalarType.BYTE_STRING;
        }
        return finishInputRecord(runtimeIO, result.taintFromExternalInput());
    }

    private static RuntimeScalar finishInputRecord(RuntimeIO runtimeIO, RuntimeScalar result) {
        if (runtimeIO.ioHandle instanceof LayeredIOHandle layeredIOHandle) {
            for (String warning : layeredIOHandle.drainUtf8InputWarnings()) {
                WarnDie.warnWithCategory(new RuntimeScalar(warning), new RuntimeScalar(""), "utf8");
            }
            result.utf8MalformedWarning = layeredIOHandle.takeDeferredMalformedUtf8Warning();
        }
        return result;
    }

    private static RuntimeScalar externalUndef() {
        return new RuntimeScalar().taintFromExternalInput();
    }

    /**
     * Reads a specified number of characters from a file handle into a scalar.
     *
     * @param args A RuntimeList containing fileHandle, scalar, length, and offset.
     * @return The number of characters read, or 0 at EOF, or undef on error.
     */
    public static RuntimeScalar read(RuntimeList args) {
        // Extract arguments from the list
        RuntimeScalar fileHandle = (RuntimeScalar) args.elements.getFirst();
        RuntimeIO fh = fileHandle.getRuntimeIO();

        RuntimeScalar targetArgument = ((RuntimeScalar) args.elements.get(1));
        RuntimeScalar scalar = targetArgument.scalarDeref();
        RuntimeScalar restored = GlobalVariable.restoreForeachAliasForIo(targetArgument);
        if (restored == null) {
            restored = GlobalVariable.restoreForeachAliasForIo(scalar);
        }
        if (restored != null) {
            scalar = restored;
        }
        RuntimeScalar length = (RuntimeScalar) args.elements.get(2);
        RuntimeScalar offset = args.elements.size() > 3
                ? (RuntimeScalar) args.elements.get(3)
                : new RuntimeScalar(0);

        if (fh instanceof TieHandle tieHandle) {
            args = args.elements.size() > 3
                    ? new RuntimeList(scalar, length, offset)
                    : new RuntimeList(scalar, length);
            return TieHandle.tiedRead(tieHandle, args);
        }

        if (fh == null) {
            getGlobalVariable("main::!").set(9);
            return new RuntimeScalar();
        }

        // Check if the IO object is set up for reading
        if (fh.ioHandle == null || fh.ioHandle instanceof org.perlonjava.runtime.io.ClosedIOHandle) {
            getGlobalVariable("main::!").set(9);
            return new RuntimeScalar();
        }

        // Convert length and offset to integers
        int lengthValue = length.getInt();
        int offsetValue = offset.getInt();

        // Handle zero-length read
        if (lengthValue == 0) {
            String currentValue = scalar.toString();
            StringBuilder scalarValue = new StringBuilder(currentValue);

            // Truncate the buffer at the offset
            if (offsetValue < 0) {
                offsetValue = scalarValue.length() + offsetValue;
                if (offsetValue < 0) {
                    offsetValue = 0;
                }
            }
            scalarValue.setLength(offsetValue);
            scalar.set(scalarValue.toString());
            return new RuntimeScalar(0);
        }

        RuntimeScalar readResult = fh.ioHandle.read(lengthValue);
        if (!readResult.getDefinedBoolean()) {
            return new RuntimeScalar();
        }

        boolean isByteData = readResult.type == RuntimeScalarType.BYTE_STRING;
        String readData = readResult.toString();
        int charsRead = isByteData ? readData.length()
                : readData.codePointCount(0, readData.length());

        if (charsRead == 0) {
            if (offsetValue != 0) {
                StringBuilder scalarValue = new StringBuilder(scalar.toString());
                if (offsetValue < 0) {
                    offsetValue = logicalLength(scalarValue, isByteData) + offsetValue;
                    if (offsetValue < 0) {
                        offsetValue = 0;
                    }
                }
                while (logicalLength(scalarValue, isByteData) < offsetValue) {
                    scalarValue.append('\0');
                }
                scalarValue.setLength(javaOffset(scalarValue, offsetValue, isByteData));
                scalar.set(scalarValue.toString());
            } else {
                scalar.set("");
            }
            return new RuntimeScalar(0);
        }

        StringBuilder scalarValue = new StringBuilder(scalar.toString());

        if (offsetValue < 0) {
            offsetValue = logicalLength(scalarValue, isByteData) + offsetValue;
            if (offsetValue < 0) {
                offsetValue = 0;
            }
        }

        int offsetChars = javaOffset(scalarValue, offsetValue, isByteData);
        int newLength = offsetChars + readData.length();
        while (logicalLength(scalarValue, isByteData) < offsetValue) {
            scalarValue.append('\0');
            offsetChars = scalarValue.length();
            newLength = offsetChars + readData.length();
        }
        scalarValue.replace(offsetChars, scalarValue.length(), readData);
        scalarValue.setLength(newLength);

        if (isByteData && (offsetValue == 0 || scalar.type != RuntimeScalarType.STRING)) {
            String s = scalarValue.toString();
            boolean safe = true;
            for (int i = 0; safe && i < s.length(); i++) {
                if (s.charAt(i) > 255) {
                    safe = false;
                    break;
                }
            }
            if (safe) {
                scalar.set(new RuntimeScalar(s.getBytes(StandardCharsets.ISO_8859_1)));
            } else {
                scalar.set(s);
            }
        } else {
            scalar.set(scalarValue.toString());
        }
        scalar.taintFromExternalInput();

        // Return the number of characters read
        return new RuntimeScalar(charsRead);
    }

    private static int logicalLength(StringBuilder value, boolean byteData) {
        return byteData ? value.length() : value.codePointCount(0, value.length());
    }

    private static int javaOffset(StringBuilder value, int logicalOffset, boolean byteData) {
        if (byteData) return Math.min(logicalOffset, value.length());
        int codePoints = Math.min(logicalOffset, value.codePointCount(0, value.length()));
        return value.offsetByCodePoints(0, codePoints);
    }
}
