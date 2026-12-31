package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.io.IOHandle;
import org.perlonjava.runtime.io.ScalarBackedIO;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8;

public class DataSection {

    /**
     * Set of package names that have already processed their DATA section
     */
    public static final class State {
        final Set<String> processedPackages = new HashSet<>();
        final Set<String> placeholderCreated = new HashSet<>();
    }

    private static State state() {
        return PerlRuntime.current().dataSectionState;
    }

    /**
     * Resets all static state for DataSection.
     * Called between test runs to prevent stale state from interfering.
     */
    public static void reset() {
        state().processedPackages.clear();
        state().placeholderCreated.clear();
    }

    /**
     * Creates a placeholder DATA filehandle for a package early in parsing.
     * This ensures the DATA filehandle exists during BEGIN block execution.
     *
     * @param parser the parser instance
     */
    public static void createPlaceholderDataHandle(Parser parser) {
        // Perl only gives a package a DATA filehandle when the source actually
        // has a __DATA__ section (or a top-level __END__), and the handle belongs
        // to the package that encloses the marker.  Creating the placeholder
        // unconditionally in the current package added a phantom `DATA` symbol to
        // whatever package happened to be current when a required file started
        // compiling, which showed up in `keys %Pkg::` (Symbol::Util t/10use.t).
        String dataPackage = dataSectionPackage(parser);
        if (dataPackage == null) {
            return;
        }

        String handleName = dataPackage + "::DATA";

        if (state().placeholderCreated.contains(handleName)) {
            return; // Already created placeholder for this package
        }

        // A nested require starts parsing in the caller's package until the
        // loaded file's package declaration is seen.  Do not let that
        // temporary package context replace the caller's populated DATA
        // handle with an empty placeholder.
        var existingGlob = GlobalVariable.getExistingGlobalIO(handleName);
        RuntimeIO existingIO = existingGlob == null ? null : existingGlob.getRuntimeIO();
        if (existingIO != null
                && !(existingIO.ioHandle instanceof org.perlonjava.runtime.io.ClosedIOHandle)) {
            state().placeholderCreated.add(handleName);
            return;
        }

        state().placeholderCreated.add(handleName);

        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Creating placeholder DATA handle for package: " + handleName);

        // Create an empty placeholder file handle that will be populated later
        RuntimeScalar emptyContent = new RuntimeScalar("");
        var fileHandle = RuntimeIO.open(emptyContent.createReference(), "<");
        if (fileHandle != null) fileHandle.markPackageDataHandle();
        GlobalVariable.getGlobalIO(handleName).setIO(fileHandle);
    }

    /**
     * Returns the package that will own this compilation unit's DATA filehandle,
     * or {@code null} when the unit has no DATA section at all.
     * <p>
     * The package is the one declared by the last {@code package NAME;} statement
     * before the marker, which is what {@link #dataHandleName} computes once
     * parsing actually reaches it. A {@code __END__} marker only produces a handle
     * for a top-level script, and then always {@code main::DATA}.
     *
     * @param parser the parser instance
     * @return the owning package name, or null when there is no DATA section
     */
    private static String dataSectionPackage(Parser parser) {
        String pending = parser.ctx.symbolTable.getCurrentPackage();
        List<LexerToken> tokens = parser.tokens;
        boolean atLineStart = true;
        boolean inComment = false;
        for (int i = 0; i < tokens.size(); i++) {
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.NEWLINE) {
                atLineStart = true;
                inComment = false;
                continue;
            }
            if (inComment) {
                continue;
            }
            if (token.type == LexerTokenType.WHITESPACE) {
                continue;
            }
            if (token.type == LexerTokenType.OPERATOR && token.text.equals("#")) {
                inComment = true;
                continue;
            }
            if (token.type != LexerTokenType.IDENTIFIER) {
                atLineStart = false;
                continue;
            }
            // CORE::__DATA__ and CORE::__END__ are alternate spellings of
            // source markers. ParsePrimary recognizes them as such, so the
            // pre-scan must create the DATA placeholder too.
            if (atLineStart && token.text.equals("CORE")
                    && i + 2 < tokens.size()
                    && tokens.get(i + 1).type == LexerTokenType.OPERATOR
                    && tokens.get(i + 1).text.equals("::")
                    && tokens.get(i + 2).type == LexerTokenType.IDENTIFIER
                    && isStandaloneMarker(tokens, i + 2)) {
                String qualifiedMarker = tokens.get(i + 2).text;
                if (qualifiedMarker.equals("__DATA__")) return pending;
                if (qualifiedMarker.equals("__END__")) {
                    return parser.isTopLevelScript ? "main" : null;
                }
            }
            switch (token.text) {
                case "__DATA__" -> {
                    if (isSourceMarker(tokens, i)) return pending;
                }
                case "__END__" -> {
                    // A non-top-level __END__ stops parsing but does not populate
                    // a DATA handle - see parseDataSection().
                    if (isSourceMarker(tokens, i)) {
                        return parser.isTopLevelScript ? "main" : null;
                    }
                }
                case "package" -> {
                    String name = readPackageName(tokens, i + 1);
                    if (name != null) {
                        pending = name;
                    }
                }
                default -> {
                }
            }
            atLineStart = false;
        }
        return null;
    }

    /** A source marker occupies the rest of its physical line. */
    private static boolean isStandaloneMarker(List<LexerToken> tokens, int markerIndex) {
        if (tokens.get(markerIndex).text.equals("__END__")) return true;
        for (int i = markerIndex + 1; i < tokens.size(); i++) {
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.WHITESPACE) continue;
            // A trailing comment is part of the marker line, not Perl source
            // following the marker. The lexer leaves comments as ordinary
            // tokens, so recognize the comment introducer and ignore the rest
            // of this physical line.
            if (token.type == LexerTokenType.OPERATOR && token.text.equals("#")) {
                while (i < tokens.size() && tokens.get(i).type != LexerTokenType.NEWLINE
                        && tokens.get(i).type != LexerTokenType.EOF) {
                    i++;
                }
                return i >= tokens.size() || tokens.get(i).type == LexerTokenType.NEWLINE
                        || tokens.get(i).type == LexerTokenType.EOF;
            }
            // Perl accepts a semicolon after either source marker.
            if (token.type == LexerTokenType.OPERATOR && token.text.equals(";")) {
                i++;
                while (i < tokens.size() && tokens.get(i).type == LexerTokenType.WHITESPACE) i++;
                if (i < tokens.size() && tokens.get(i).type == LexerTokenType.OPERATOR
                        && tokens.get(i).text.equals("#")) {
                    while (i < tokens.size() && tokens.get(i).type != LexerTokenType.NEWLINE
                            && tokens.get(i).type != LexerTokenType.EOF) i++;
                }
                return i >= tokens.size() || tokens.get(i).type == LexerTokenType.NEWLINE
                        || tokens.get(i).type == LexerTokenType.EOF;
            }
            return token.type == LexerTokenType.NEWLINE || token.type == LexerTokenType.EOF;
        }
        return true;
    }

    /**
     * Returns whether an identifier token is a source-level DATA/END marker.
     * DATA markers occupy the rest of a physical line, optionally qualified
     * with CORE::. __END__ terminates source at the marker and ignores the
     * remainder of its line.
     */
    static boolean isSourceMarker(List<LexerToken> tokens, int markerIndex) {
        if (markerIndex < 0 || markerIndex >= tokens.size()) return false;
        LexerToken marker = tokens.get(markerIndex);
        if (marker.type != LexerTokenType.IDENTIFIER
                || !(marker.text.equals("__DATA__") || marker.text.equals("__END__"))) {
            return false;
        }

        int lineStartToken = markerIndex;
        boolean qualified = false;
        if (markerIndex >= 2
                && tokens.get(markerIndex - 1).type == LexerTokenType.OPERATOR
                && tokens.get(markerIndex - 1).text.equals("::")
                && tokens.get(markerIndex - 2).type == LexerTokenType.IDENTIFIER
                && tokens.get(markerIndex - 2).text.equals("CORE")) {
            lineStartToken = markerIndex - 2;
            qualified = true;
        }
        if (qualified) {
            for (int i = lineStartToken - 1; i >= 0; i--) {
                LexerToken previous = tokens.get(i);
                if (previous.type == LexerTokenType.WHITESPACE) continue;
                if (previous.type == LexerTokenType.NEWLINE) break;
                return false;
            }
        } else {
            // An unqualified __DATA__ / __END__ preceded by a sigil ($__DATA__),
            // package separator (Foo::__DATA__), arrow, brace, or 'sub' is an
            // identifier/variable/sub name, not a source-level marker.
            for (int i = markerIndex - 1; i >= 0; i--) {
                LexerToken previous = tokens.get(i);
                if (previous.type == LexerTokenType.WHITESPACE) continue;
                if (previous.type == LexerTokenType.OPERATOR
                        && (previous.text.equals("$") || previous.text.equals("@")
                            || previous.text.equals("%") || previous.text.equals("&")
                            || previous.text.equals("*") || previous.text.equals("$#")
                            || previous.text.equals("::") || previous.text.equals("->")
                            || previous.text.equals("{"))) {
                    return false;
                }
                if (previous.type == LexerTokenType.IDENTIFIER && previous.text.equals("sub")) {
                    return false;
                }
                break;
            }
        }
        // __END__ terminates source at the marker itself; any remaining text
        // on that physical line is payload and must not be parsed as Perl.
        if (marker.text.equals("__END__")) return true;
        return isStandaloneMarker(tokens, markerIndex);
    }

    /**
     * Reads a possibly qualified package name starting at {@code index}.
     *
     * @param tokens the token list
     * @param index  index just past the {@code package} keyword
     * @return the package name, or null when no name follows
     */
    private static String readPackageName(List<LexerToken> tokens, int index) {
        StringBuilder name = new StringBuilder();
        boolean expectIdentifier = true;
        for (int i = index; i < tokens.size(); i++) {
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.WHITESPACE || token.type == LexerTokenType.NEWLINE) {
                if (name.isEmpty()) {
                    continue;
                }
                break;
            }
            if (expectIdentifier && token.type == LexerTokenType.IDENTIFIER) {
                name.append(token.text);
                expectIdentifier = false;
            } else if (!expectIdentifier
                    && token.type == LexerTokenType.OPERATOR
                    && token.text.equals("::")) {
                name.append("::");
                expectIdentifier = true;
            } else {
                break;
            }
        }
        return expectIdentifier ? null : name.toString();
    }

    /**
     * Creates or updates a DATA filehandle for a package.
     *
     * @param parser     the parser instance
     * @param handleName fully-qualified DATA handle name
     * @param content    the content after __DATA__ or __END__
     */
    public static void createDataHandle(Parser parser, String handleName, String content) {
        createDataHandle(parser, handleName, content, 0);
    }

    private static void createDataHandle(
            Parser parser, String handleName, String content, int initialPosition) {
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Populating DATA handle for package: " + handleName + " with content: " + content);

        // Get the existing RuntimeIO (which should be the placeholder we created earlier)
        RuntimeIO existingIO = GlobalVariable.getGlobalIO(handleName).getRuntimeIO();

        if (existingIO != null) {
            existingIO.markPackageDataHandle();
            // Update the existing IO handle with new content instead of replacing it
            // This ensures that any aliased handles (like *ARGV = *DATA) continue to work
            RuntimeScalar contentScalar = dataContentScalar(content);
            ScalarBackedIO newScalarIO = new ScalarBackedIO(contentScalar);
            newScalarIO.seek(initialPosition, IOHandle.SEEK_SET);
            existingIO.replaceIOHandle(newScalarIO);
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Updated existing DATA handle with new content");
        } else {
            // Fallback: create new handle if no placeholder exists
            RuntimeScalar contentScalar = dataContentScalar(content);
            var fileHandle = RuntimeIO.open(contentScalar.createReference(), "<");
            if (fileHandle != null) fileHandle.markPackageDataHandle();
            fileHandle.ioHandle.seek(initialPosition, IOHandle.SEEK_SET);
            GlobalVariable.getGlobalIO(handleName).setIO(fileHandle);
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Created new DATA handle");
        }
    }

    private static String dataHandleName(Parser parser, String markerText) {
        // Perl treats top-level __END__ as main::DATA even if the marker appears
        // after a package declaration. __DATA__ remains package-relative.
        if (markerText.equals("__END__") && parser.isTopLevelScript) {
            return "main::DATA";
        }
        return parser.ctx.symbolTable.getCurrentPackage() + "::DATA";
    }

    /**
     * Checks if a token represents an end-of-file marker.
     * This includes EOF tokens and special characters like ^D (EOT) and ^Z (SUB).
     *
     * @param token the token to check
     * @return true if the token is an end marker, false otherwise
     */
    static boolean isEndMarker(LexerToken token) {
        if (token.type == LexerTokenType.EOF) {
            return true;
        }
        if (token.type == LexerTokenType.STRING) {
            return token.text.equals(String.valueOf((char) 4)) ||  // ^D (EOT)
                    token.text.equals(String.valueOf((char) 26));    // ^Z (SUB)
        }
        return false;
    }

    /**
     * Extracts DATA section content from raw file bytes.
     * In Perl 5, &lt;DATA&gt; reads raw bytes from the file by default. When
     * {@code use utf8} is active, a {@code :utf8} IO layer is applied to the
     * DATA handle (handled by the caller), matching Perl 5 behavior.
     *
     * @param rawBytes    the raw file bytes (after BOM removal)
     * @param markerText  the marker to search for ("__DATA__" or "__END__")
     * @return the DATA content as a string (Latin-1 encoded), or null if marker not found
     */
    private record RawDataHandle(String content, int initialPosition) {}

    private static RawDataHandle extractDataFromRawBytes(byte[] rawBytes, String markerText) {
        byte[] marker = markerText.getBytes(StandardCharsets.US_ASCII);
        byte[] corePrefix = "CORE::".getBytes(StandardCharsets.US_ASCII);
        int markerLen = marker.length;

        // Search for the marker at the start of a line in raw bytes
        for (int i = 0; i <= rawBytes.length - markerLen; i++) {
            // Check that we're at the start of a line (position 0 or after \n)
            if (i > 0 && rawBytes[i - 1] != '\n') {
                continue;
            }

            // __DATA__/__END__ may be written as CORE::__DATA__/CORE::__END__.
            // The lexer consumes CORE:: before handing the marker to this
            // routine, so account for that prefix in the raw source too.
            int markerOffset = i;
            if (!matchesAt(rawBytes, markerOffset, marker)) {
                if (!matchesAt(rawBytes, markerOffset, corePrefix)
                        || !matchesAt(rawBytes, markerOffset + corePrefix.length, marker)) {
                    continue;
                }
                markerOffset += corePrefix.length;
            }

            // Verify the marker is followed by whitespace/newline/EOF (not part of a longer identifier)
            int afterMarker = markerOffset + markerLen;
            if (afterMarker < rawBytes.length) {
                byte next = rawBytes[afterMarker];
                if (next != '\n' && next != '\r' && next != ' ' && next != '\t' && next != ';') {
                    continue; // Part of a longer identifier
                }
            }

            // Skip past the marker, accepted semicolon, trailing
            // whitespace/comment and the marker line's newline.
            int dataStart = afterMarker;
            if (dataStart < rawBytes.length && rawBytes[dataStart] == ';') {
                dataStart++;
            }
            // Skip spaces/tabs
            while (dataStart < rawBytes.length && (rawBytes[dataStart] == ' ' || rawBytes[dataStart] == '\t')) {
                dataStart++;
            }
            if (dataStart < rawBytes.length && rawBytes[dataStart] == '#') {
                while (dataStart < rawBytes.length
                        && rawBytes[dataStart] != '\n' && rawBytes[dataStart] != '\r') {
                    dataStart++;
                }
            }
            // Skip the newline (\n or \r\n)
            if (dataStart < rawBytes.length && rawBytes[dataStart] == '\r') {
                dataStart++;
            }
            if (dataStart < rawBytes.length && rawBytes[dataStart] == '\n') {
                dataStart++;
            }

            // Always store as Latin-1 (each byte = one character) to preserve raw bytes.
            // The DATA handle's encoding layer (applied by parseDataSection) handles
            // UTF-8 decoding at read time when `use utf8` is active.
            return new RawDataHandle(
                    new String(rawBytes, StandardCharsets.ISO_8859_1),
                    dataStart);
        }

        return null; // Marker not found
    }

    private static boolean matchesAt(byte[] source, int offset, byte[] expected) {
        if (offset < 0 || offset + expected.length > source.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if (source[offset + i] != expected[i]) return false;
        }
        return true;
    }

    static int parseDataSection(Parser parser, int tokenIndex, List<LexerToken> tokens, LexerToken token) {
        if (token.text.equals("__DATA__") || token.text.equals("__END__")) {
            parser.dataSectionTokenIndex = tokenIndex;
        }
        String handleName = dataHandleName(parser, token.text);

        // Check if this package has already processed its DATA section.
        // However, allow re-processing if the DATA handle was closed (e.g., module
        // was re-required after delete $INC{...}). This is needed because modules
        // like ConfigData.pm close DATA after reading and expect a fresh handle on reload.
        State state = state();
        if (state.processedPackages.contains(handleName)) {
            RuntimeIO existingIO = GlobalVariable.getGlobalIO(handleName).getRuntimeIO();
            if (existingIO != null && !(existingIO.ioHandle instanceof org.perlonjava.runtime.io.ClosedIOHandle)) {
                return tokens.size();
            }
            // Handle was closed — allow re-processing
            state.processedPackages.remove(handleName);
            state.placeholderCreated.remove(handleName);
        }

        if (token.text.equals("__DATA__") || token.text.equals("__END__")) {
            // __END__ should always stop parsing, but only top-level scripts (and __DATA__) should
            // populate the DATA handle content.
            boolean populateData = token.text.equals("__DATA__") || parser.isTopLevelScript;
            // A required file's __END__ only terminates that file. Its parser can still be in
            // the caller's package when the marker is reached, so recording that package here
            // would make the caller's later __DATA__ look like it had already been processed.
            if (populateData) {
                state.processedPackages.add(handleName);
            }

            tokenIndex++;

            if (tokenIndex < tokens.size()
                    && tokens.get(tokenIndex).type == LexerTokenType.OPERATOR
                    && tokens.get(tokenIndex).text.equals(";")) {
                tokenIndex++;
            }

            // Skip any whitespace immediately after __DATA__
            while (tokenIndex < tokens.size() && tokens.get(tokenIndex).type == LexerTokenType.WHITESPACE) {
                tokenIndex++;
            }

            // A trailing comment belongs to the marker line and must not be
            // exposed through DATA when a source buffer has no raw byte copy.
            if (tokenIndex < tokens.size() && tokens.get(tokenIndex).type == LexerTokenType.OPERATOR
                    && tokens.get(tokenIndex).text.equals("#")) {
                while (tokenIndex < tokens.size()
                        && !(tokens.get(tokenIndex).type == LexerTokenType.NEWLINE
                        && "\n".equals(tokens.get(tokenIndex).text))
                        && tokens.get(tokenIndex).type != LexerTokenType.EOF) {
                    tokenIndex++;
                }
            }

            // Skip the newline after __DATA__
            if (tokenIndex < tokens.size() && tokens.get(tokenIndex).type == LexerTokenType.NEWLINE) {
                tokenIndex++;
            }

            if (populateData) {
                // Try to extract DATA content from raw file bytes first.
                // This preserves non-UTF-8 bytes (e.g., Latin-1) that would be corrupted
                // by the UTF-8 decoding that happens when reading source files.
                // In Perl 5, <DATA> reads raw bytes from the file.
                byte[] rawBytes = parser.ctx.compilerOptions.rawCodeBytes;
                boolean useUtf8 = parser.ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8);
                RawDataHandle rawContent = null;
                if (rawBytes != null) {
                    rawContent = extractDataFromRawBytes(rawBytes, token.text);
                }

                if (rawContent != null) {
                    createDataHandle(
                            parser,
                            handleName,
                            rawContent.content(),
                            rawContent.initialPosition());
                } else {
                    // String/eval callers do not have raw source bytes. Rebuild the
                    // complete token stream so DATA still behaves like a source-file
                    // handle: its initial position is after the marker, while seek(0)
                    // exposes the source and marker that precede the payload.
                    StringBuilder sourceContent = new StringBuilder();
                    int initialPosition = 0;
                    for (int index = 0; index < tokens.size(); index++) {
                        if (index == tokenIndex) {
                            initialPosition = sourceContent.toString()
                                    .getBytes(StandardCharsets.ISO_8859_1).length;
                        }
                        LexerToken currentToken = tokens.get(index);
                        if (isEndMarker(currentToken)) break;
                        sourceContent.append(currentToken.text);
                    }
                    createDataHandle(parser, handleName, sourceContent.toString(), initialPosition);
                }

                // When `use utf8` is active, apply :utf8 layer to the DATA handle.
                // This matches Perl 5 behavior where the DATA handle inherits the
                // source encoding pragma, decoding UTF-8 bytes at read time.
                if (useUtf8) {
                    RuntimeIO dataIO = GlobalVariable.getGlobalIO(handleName).getRuntimeIO();
                    if (dataIO != null) {
                        dataIO.binmode(":utf8");
                    }
                }
            }
        }
        // Return tokens.size() to indicate we've consumed everything
        return tokens.size();
    }

    /**
     * DATA is a byte-oriented handle.  Raw source extraction represents each
     * source byte as one ISO-8859-1 code point, so retain that representation
     * as BYTE_STRING instead of accidentally turning it into a Unicode scalar.
     * Token-stream fallbacks may contain real code points and must remain
     * ordinary strings.
     */
    private static RuntimeScalar dataContentScalar(String content) {
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) > 0xFF) {
                return new RuntimeScalar(content);
            }
        }
        return new RuntimeScalar(content.getBytes(StandardCharsets.ISO_8859_1));
    }
}
