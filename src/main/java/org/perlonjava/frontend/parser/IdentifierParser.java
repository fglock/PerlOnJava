package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.lang.UProperty;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.operators.PerlUtfString;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.PerlParserException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The IdentifierParser class is responsible for parsing complex Perl identifiers
 * from a list of tokens, excluding the sigil (e.g., $, @, %).
 */
public class IdentifierParser {
    static boolean isPerlIdentifierStart(int codePoint) {
        return codePoint == '_' || UCharacter.hasBinaryProperty(codePoint, UProperty.XID_START)
                || isNewerPerlXidStart(codePoint);
    }

    private static boolean isNewerPerlXidStart(int cp) {
        return cp == 0x088F || cp == 0x0C5C || cp == 0x0CDC || cp == 0x1885 || cp == 0x1886
                || cp == 0x2118 || cp == 0x212E || cp == 0x3007 || cp == 0x3038 || cp == 0x3039 || cp == 0x303A
                || cp == 0xA7CE || cp == 0xA7CF || cp == 0xA7D2 || cp == 0xA7D4 || cp == 0xA7F1
                || cp == 0x0558 || cp == 0x058B || cp == 0x058C || cp == 0x208F
                || cp == 0xA7DD || cp == 0xA7E2 || cp == 0xAB6C || cp == 0xAB6D
                || (cp >= 0x16EE && cp <= 0x16F0)
                || (cp >= 0x2160 && cp <= 0x217F)
                || (cp >= 0x2180 && cp <= 0x2182)
                || (cp >= 0x2185 && cp <= 0x2188)
                || (cp >= 0x209D && cp <= 0x209F)
                || (cp >= 0x3021 && cp <= 0x3029)
                || (cp >= 0xA6E6 && cp <= 0xA6EF);
    }


    private static boolean isIdentifierTooLong(StringBuilder variableName, boolean isTypeglob) {
        // perl5_t/t/comp/parser.t builds boundary cases using UTF-8 byte length.
        // With 4-byte UTF-8 identifier characters, the boundary is 255 * 4 = 1020 bytes.
        // Perl has a slightly different boundary for typeglob identifiers:
        //   - $ / @ / % / & / $# contexts: 1020 bytes is already too long
        //   - * (typeglob) context: 1020 bytes is allowed; only > 1020 is too long
        int byteLen = variableName.toString().getBytes(StandardCharsets.UTF_8).length;
        return isTypeglob ? byteLen > 1020 : byteLen >= 1020;
    }

    /**
     * Parses a complex Perl identifier from the list of tokens, excluding the sigil.
     * This method handles identifiers that may be enclosed in braces.
     *
     * @param parser The parser object containing the tokens and current parsing state.
     * @return The parsed identifier as a String, or null if there is no valid identifier.
     */
    public static String parseComplexIdentifier(Parser parser) {
        return parseComplexIdentifier(parser, false);
    }

    public static String parseComplexIdentifier(Parser parser, boolean isTypeglob) {
        // Save the current token index to allow backtracking if needed
        int saveIndex = parser.tokenIndex;

        // Skip whitespace (including newlines) to find the start of the identifier.
        // Perl allows newlines between sigil and variable name (e.g. "$ \n var" is valid).
        int afterWs = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        boolean skippedWhitespace = afterWs != parser.tokenIndex;
        parser.tokenIndex = afterWs;

        // Whitespace between sigil and an identifier is allowed in Perl (e.g. "$ var"),
        // but whitespace characters themselves are not valid length-1 variable names.
        // If we consumed whitespace and the following token does not look like an identifier,
        // treat it as a syntax error (e.g. "$\t", "$ ").
        if (skippedWhitespace) {
            LexerToken tokenAfter = parser.tokens.get(parser.tokenIndex);
            if (tokenAfter.type == LexerTokenType.EOF) {
                parser.throwError("syntax error");
            }

            // Perl does not allow most punctuation names after whitespace.
            // `%%` is the exception: `% %` is a hash named `%`.
            // For example "$\t = 4" must remain a syntax error, not "$= 4".
            if (tokenAfter.type == LexerTokenType.OPERATOR
                    && tokenAfter.text.length() == 1
                    && "!|/*+-<>&~.='?()".indexOf(tokenAfter.text.charAt(0)) >= 0) {
                parser.throwError("syntax error");
            }
        }

        // Check if the identifier is enclosed in braces
        boolean insideBraces = false;
        if (parser.tokens.get(parser.tokenIndex).text.equals("{")) {
            insideBraces = true;
            parser.tokenIndex++; // Consume the opening brace
        }

        // Parse the identifier using the inner method
        String identifier = parseComplexIdentifierInner(parser, insideBraces, isTypeglob);

        // If an identifier was found, and it was inside braces, ensure the braces are properly closed
        if (identifier != null && insideBraces) {
            // Skip any whitespace after the identifier
            parser.tokenIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);

            // Check for the closing brace
            if (parser.tokens.get(parser.tokenIndex).text.equals("}")) {
                parser.tokenIndex++; // Consume the closing brace
                return identifier;
            } else {
                // If the closing brace is not found, backtrack to the saved index
                // This indicates that we found `${expression}` instead of `${identifier}`
                parser.tokenIndex = saveIndex;
                return null;
            }
        }

        // Return the parsed identifier, or null if no valid identifier was found
        if (identifier == null) {
            parser.tokenIndex = saveIndex;
        }
        return identifier;
    }

    /**
     * Helper method to check if a single quote can be treated as a package separator.
     * It should only be a separator when preceded by an identifier/number and followed by an identifier.
     *
     * @param parser       The parser object
     * @param variableName The identifier built so far
     * @return true if the single quote should be treated as a package separator
     */
    private static boolean isSingleQuotePackageSeparator(Parser parser, StringBuilder variableName) {
        // Single quote is only a package separator if:
        // 1. We have something before it (not at the start)
        // 2. The next token is an identifier or number that can continue the name
        if (variableName.length() == 0) {
            return false;
        }

        LexerToken nextToken = parser.tokens.get(parser.tokenIndex + 1);

        // Check if next token can be part of an identifier
        return nextToken.type == LexerTokenType.IDENTIFIER || nextToken.type == LexerTokenType.NUMBER;
    }

    /** True if any code point in {@code s} is outside U+007F (Perl BEGIN-stash quirk for legacy {@code '} with UTF-8 names). */
    private static boolean containsNonAsciiCodePoint(CharSequence s) {
        for (int i = 0, n = s.length(); i < n; ) {
            int cp = Character.codePointAt(s, i);
            if (cp > 0x7F) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static boolean isSpecialVariable(String name) {
        // Special variables that can't be package-qualified
        // These are single-character special variables in Perl
        return name.equals("/") ||   // input record separator
               name.equals("\\") ||  // output record separator
               name.equals("|") ||   // output field separator
               name.equals(",") ||   // output field separator
               name.equals(";") ||   // statement terminator
               name.equals(":") ||   // format lines per page
               name.equals("'") ||   // last pattern match result
               name.equals("`") ||   // last read line
               name.equals("!") ||   // errno
               name.equals("?") ||   // child error status
               name.equals("$") ||   // process id
               name.equals(".") ||   // input line number
               name.equals("%") ||   // hash slice
               name.equals("&");     // last regex match result
    }

    /**
     * Parses the inner part of a complex identifier, handling cases where the identifier
     * may be enclosed in braces.
     *
     * @param parser       The parser object containing the tokens and current parsing state.
     * @param insideBraces A boolean indicating if the identifier is enclosed in braces.
     * @return The parsed identifier as a String, or null if there is no valid identifier.
     */
    public static String parseComplexIdentifierInner(Parser parser, boolean insideBraces) {
        return parseComplexIdentifierInner(parser, insideBraces, false);
    }

    public static String parseComplexIdentifierInner(Parser parser, boolean insideBraces, boolean isTypeglob) {
        // Perl allows whitespace between the sigil and the variable name (e.g. "$ a" parses as "$a").
        // Perl also allows newlines between sigil and variable name.
        // But if whitespace is skipped and the next token is not a valid identifier start (e.g. "$\t = 4"),
        // the variable name is missing and we should trigger a plain "syntax error".
        int wsStart = parser.tokenIndex;
        // Skip whitespace (including newlines) to find the start of the identifier.
        parser.tokenIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        boolean skippedWhitespace = parser.tokenIndex != wsStart;

        boolean isFirstToken = true;
        StringBuilder variableName = new StringBuilder();

        LexerToken token = parser.tokens.get(parser.tokenIndex);
        LexerToken nextToken = parser.tokens.get(parser.tokenIndex + 1);

        // Perl ignores embedded NUL bytes between a sigil and the following
        // identifier (`$\0name`, `@\0name`, ...).  Keep other control-byte
        // diagnostics intact; this normalization is only for the separator
        // position before an identifier starts.
        while (token.type == LexerTokenType.STRING && token.text.equals("\0")
                && (nextToken.type == LexerTokenType.IDENTIFIER
                // The lexer classifies word operators such as `eq` as
                // OPERATOR, but Perl still permits them as a variable name
                // after a sigil.
                || (nextToken.type == LexerTokenType.OPERATOR && !nextToken.text.isEmpty()
                && (Character.isLetter(nextToken.text.charAt(0)) || nextToken.text.charAt(0) == '_')))) {
            parser.tokenIndex++;
            token = parser.tokens.get(parser.tokenIndex);
            nextToken = parser.tokens.get(parser.tokenIndex + 1);
        }

        // Reject ASCII control characters before any identifier lookahead.  In
        // particular, EOT (0x04) and SUB (0x1a) historically reached the generic
        // variable loop and advanced across both EOF sentinels, leaking an
        // IndexOutOfBoundsException through eval/evalbytes instead of Perl's
        // compile-time diagnostic.
        if (token.type == LexerTokenType.STRING && !token.text.isEmpty()) {
            int firstCodePoint = token.text.codePointAt(0);
            if (firstCodePoint < 0x20 || firstCodePoint == 0x7f) {
                String hex = insideBraces
                        ? String.format("\\x%02x", firstCodePoint)
                        : "\\x{" + Integer.toHexString(firstCodePoint) + "}";
                throw new PerlCompilerException("Unrecognized character " + hex + ";");
            }
        }

        // Unicode eval source accepts Unicode identifier characters. Byte
        // source, whether it comes from evalbytes or an ordinary eval of an
        // un-upgraded scalar, retains Perl's byte-oriented identifier rules.
        boolean utf8Enabled = parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_UTF8)
                && !parser.ctx.compilerOptions.isEvalbytes;
        if ((parser.ctx.compilerOptions.isEvalbytes || parser.ctx.compilerOptions.isByteStringSource)
                && token.type == LexerTokenType.IDENTIFIER) {
            // The Lexer may have greedily consumed non-ASCII identifier parts into a single IDENTIFIER token.
            // Under evalbytes, those are not allowed for length-2+ variables.
            String id = token.text;
            if (id.length() > 1) {
                for (int i = 0; i < id.length(); ) {
                    int cp = id.codePointAt(i);
                    if (cp > 127) {
                        String hex = parser.ctx.compilerOptions.isByteStringSource
                                ? String.format("\\x%02X", cp)
                                : "\\x{" + Integer.toHexString(cp) + "}";
                        parser.throwCleanError("Unrecognized character " + hex
                                + "; marked by <-- HERE after $x =<-- HERE near column 5");
                    }
                    i += Character.charCount(cp);
                }
            }
        }

        if (skippedWhitespace) {
            // Perl allows "$ a" (whitespace before an identifier). But if whitespace is followed by
            // something that cannot start an identifier (e.g. "$\t = 4"), Perl reports a syntax error.
            // Signal "missing variable name" to the caller by returning the empty string.
            if (token.type != LexerTokenType.IDENTIFIER
                    && token.type != LexerTokenType.NUMBER
                    && token.type != LexerTokenType.STRING
                    && !(token.text.equals("'")
                            && (nextToken.type == LexerTokenType.IDENTIFIER
                                    || nextToken.type == LexerTokenType.NUMBER))
                    // Whitespace also separates a sigil from a
                    // punctuation-named variable: `% %` is `%%`, just as
                    // `$ ;` is `$;`.  Keep it eligible for the ordinary
                    // punctuation-variable handling below.
                    && !token.text.equals("%")) {
                return "";
            }
        }

        // Special case: Handle ellipsis inside braces - ${...} should be parsed as a block, not as ${.}
        if (insideBraces && token.type == LexerTokenType.OPERATOR && token.text.equals("...")) {
            // Return null to force fallback to block parsing for ellipsis inside braces
            return null;
        }

        // Special case for special variables like `$|`, `$'`, `$(`, `$)`, etc.
        char firstChar = token.text.charAt(0);
        if (token.type == LexerTokenType.OPERATOR && "!|/*+-<>&~.=%'?()]".indexOf(firstChar) >= 0) {
            // Inside ${...}, ++ and -- start prefix increment/decrement
            // expressions. Do not split their lexer token into a punctuation
            // variable and leave the remainder as an unrelated unary operator.
            if (insideBraces && (token.text.equals("++") || token.text.equals("--"))) {
                return null;
            }
            // Special case: * followed by { is glob dereference when inside braces
            // @{*{expr}} should be parsed as @{ *{expr} }, not @*{expr} (hash slice on @*)
            // But @*{key} outside braces IS a hash slice on @*, so only apply when insideBraces
            // This is critical for Moo's extends: @{*{_getglob("${target}::ISA")}} = @_
            // Without this fix, *{expr} is incorrectly parsed as special variable $* followed by {expr}
            if (insideBraces && firstChar == '*' && nextToken.text.equals("{")) {
                return null; // Force fallback to expression parsing for glob dereference
            }
            // Special case: & followed by { is subroutine call when inside braces
            // %{&{$code}} should be parsed as %{ &{$code} }, not %&{$code} (hash subscript on %&)
            if (insideBraces && firstChar == '&' && nextToken.text.equals("{")) {
                return null; // Force fallback to expression parsing for subroutine call
            }
            // Special case: + followed by { is unary plus forcing hash constructor when inside braces
            // %{+{@a}} should be parsed as %{ +{@a} }, not %+{@a} (hash subscript on %+)
            // This is the canonical Perl idiom for disambiguating hash constructors from blocks
            if (insideBraces && firstChar == '+' && nextToken.text.equals("{")) {
                return null; // Force fallback to expression parsing for unary plus + hash constructor
            }
            // Check if this is a leading single quote followed by an identifier ($'foo means $main::foo)
            // BUT: inside ${...}, a leading ' starts a string literal expression (e.g. ${'Foo::'})
            // and must not be treated as the legacy package separator. Returning null here forces
            // parseBracedVariable to fall back to parseBlock, which evaluates the string literal.
            if (firstChar == '\'' && !insideBraces
                    && (nextToken.type == LexerTokenType.IDENTIFIER || nextToken.type == LexerTokenType.NUMBER)) {
                // This is $'foo which means $main::foo
                // We convert it to ::foo internally (leading :: means main::)
                variableName.append("::");
                parser.tokenIndex++;
                token = parser.tokens.get(parser.tokenIndex);
                nextToken = parser.tokens.get(parser.tokenIndex + 1);
                // Continue to parse the rest of the identifier - fall through to main loop
            } else if (firstChar == '\'' && insideBraces) {
                // Inside ${...}: the ' starts a string literal — fail identifier parsing so the
                // caller falls through to parseBlock and evaluates 'Foo::' as a normal expression.
                return null;
            } else {
                // Either it's a special variable like $' (postmatch), $| (autoflush), etc.
                // Consume the character from the token (which might be "|=" or just "|")
                variableName.append(TokenUtils.consumeChar(parser));
                return variableName.toString(); // Returns "'" for $', "|" for $|, etc.
            }
        }

        // FIXED: Explicitly reject WHITESPACE tokens as invalid identifier starts
        if (token.type == LexerTokenType.WHITESPACE) {
            int cp = token.text.codePointAt(0);
            String hex = cp > 255
                    ? "\\x{" + Integer.toHexString(cp) + "}"
                    : String.format("\\x%02x", cp);
            throw new PerlCompilerException("Unrecognized character " + hex + ";");
        }

        if (token.type == LexerTokenType.STRING) {
            // Assert valid Unicode start of identifier - \p{XID_Start}. Use Perl logical first
            // character (U+FFFD<HEX> markers decode to their UV) so uni/variables.t matches Perl.
            String id = token.text;
            long cpL = PerlUtfString.firstCodePointPerlUnsigned(id);
            int firstJavaCp = id.codePointAt(0);
            boolean invalidPlane =
                    Long.compareUnsigned(cpL, 0x10FFFFL) > 0 || (cpL >= 0xD800L && cpL <= 0xDFFFL);
            int cp = (int) cpL;
            boolean valid =
                    !invalidPlane && isPerlIdentifierStart(cp);

            // Under 'no utf8', Perl allows many non-ASCII bytes as length-1 variables.
            // Only enforce XID_START there for multi-character identifiers.
            boolean hasMoreIdentifierContent = insideBraces
                    && (nextToken.type == LexerTokenType.IDENTIFIER || nextToken.type == LexerTokenType.NUMBER);
            boolean mustValidateStart = utf8Enabled || id.length() > 1 || hasMoreIdentifierContent;

            // Always reject the Unicode replacement character: it usually indicates an invalid byte sequence.
            // Perl reports these as unrecognized bytes (e.g. \xB6 in comp/parser_run.t test 66).
            // Also reject control characters (0x00-0x1F, 0x7F) as identifier starts.
            // Reject control characters and other non-graphic bytes that Perl treats as invalid variable names.
            // In particular, C1 controls (0x80-0x9F) must always be rejected.
            // Under `no utf8` / `evalbytes`, reject whitespace-like and format/control characters even
            // for length-1 variables.
            boolean rejectEvenAsLengthOne = !utf8Enabled
                    && id.length() == 1
                    && Character.charCount(firstJavaCp) == id.length()
                    && (UCharacter.hasBinaryProperty(firstJavaCp, UProperty.WHITE_SPACE)
                    || UCharacter.getType(firstJavaCp) == UCharacter.FORMAT
                    || UCharacter.getType(firstJavaCp) == UCharacter.CONTROL);

            if (invalidPlane
                    || firstJavaCp == 0xFFFD
                    || firstJavaCp < 32
                    || firstJavaCp == 127
                    || (firstJavaCp >= 0x80 && firstJavaCp <= 0x9F)
                    || rejectEvenAsLengthOne
                    || (mustValidateStart && !valid)) {
                String hex;
                if (invalidPlane || (mustValidateStart && !valid && cpL >= 0x100)) {
                    hex = "\\x{" + Long.toUnsignedString(cpL, 16).toLowerCase(Locale.ROOT) + "}";
                } else if (firstJavaCp == 0xFFFD) {
                    hex = utf8Enabled ? "\\x{fffd}" : "\\xB6";
                } else {
                    if (cp < 32 || cp == 127) {
                        // Perl formats control bytes differently depending on the syntactic form.
                        // In ${...} contexts it commonly uses \xNN, while for bare length-1 identifiers
                        // (e.g. \x{0}) it uses \x{n}.
                        if (insideBraces) {
                            hex = String.format("\\x%02x", cp);
                        } else {
                            hex = "\\x{" + Integer.toHexString(cp) + "}";
                        }
                    } else if (cp <= 255) {
                        if (insideBraces) {
                            // Inside ${...}, Perl formats non-ASCII bytes as \xNN (uppercase, no braces)
                            hex = String.format("\\x%02X", cp);
                        } else {
                            hex = "\\x{" + Integer.toHexString(cp) + "}";
                        }
                    } else {
                        hex = "\\x{" + Integer.toHexString(cp) + "}";
                    }
                }
                // RT #124216: an illegal interpolated variable character at
                // end-of-file must use the enclosing quoted-string syntax
                // diagnostic, not the internal ${...} marker.
                if (cpL == 0x3030
                        && parser.tokenIndex + 1 < parser.tokens.size()
                        && parser.tokens.get(parser.tokenIndex + 1).type == LexerTokenType.EOF) {
                    throw new PerlParserException("syntax error at - line 1, near \"$" + id
                            + "\"\nExecution of - aborted due to compilation errors.");
                }
                // Use clean error message format to match Perl's exact format
                parser.throwCleanError("Unrecognized character " + hex + "; marked by <-- HERE after ${ <-- HERE near column 4");
            }
        }

        if (insideBraces && token.type == LexerTokenType.IDENTIFIER) {
            // Some invalid bytes can be tokenized as IDENTIFIER (e.g. U+FFFD replacement).
            // Validate start char in the same way as for STRING tokens so we can emit the
            // expected Perl diagnostic (comp/parser_run.t test 66).
            String id = token.text;
            if (!id.isEmpty()) {
                long cpL = PerlUtfString.firstCodePointPerlUnsigned(id);
                int firstJavaCp = id.codePointAt(0);
                boolean invalidPlane =
                        Long.compareUnsigned(cpL, 0x10FFFFL) > 0 || (cpL >= 0xD800L && cpL <= 0xDFFFL);
                int cp = (int) cpL;
                boolean valid =
                        !invalidPlane && isPerlIdentifierStart(cp);

                boolean mustValidateStart = utf8Enabled || id.length() > 1;

                if (mustValidateStart && !valid) {
                    String hex;
                    if (invalidPlane || cpL >= 0x100) {
                        hex = "\\x{" + Long.toUnsignedString(cpL, 16).toLowerCase(Locale.ROOT) + "}";
                    } else if (firstJavaCp == 0xFFFD) {
                        hex = "\\xB6";
                    } else if (cp <= 255) {
                        hex = String.format("\\\\x%02X", cp);
                    } else {
                        hex = "\\x{" + Integer.toHexString(cp) + "}";
                    }
                    if (cpL == 0x3030
                            && parser.tokenIndex + 1 < parser.tokens.size()
                            && parser.tokens.get(parser.tokenIndex + 1).type == LexerTokenType.EOF) {
                        throw new PerlParserException("syntax error at - line 1, near \"$" + id
                                + "\"\nExecution of - aborted due to compilation errors.");
                    }
                    parser.throwCleanError("Unrecognized character " + hex + "; marked by <-- HERE after ${ <-- HERE near column 4");
                }
            }
        }

        while (true) {
            // Check for various token types that can form part of an identifier
            if (token.type == LexerTokenType.OPERATOR || token.type == LexerTokenType.NUMBER || token.type == LexerTokenType.STRING) {
                if (token.text.equals("{")) {
                    String prefix = variableName.toString();
                    if (prefix.isEmpty()) {
                        // `${` is not a valid name
                        return null;
                    }
                    return variableName.toString();
                }
                if (token.text.equals(";")) {
                    String prefix = variableName.toString();
                    if (prefix.equals("")) {
                        // `$;` is a valid name
                        variableName.append(token.text);
                        parser.tokenIndex++;
                        return variableName.toString();
                    }
                    return prefix;
                }
                if (token.text.equals(":")) {
                    String prefix = variableName.toString();
                    if (prefix.isEmpty()) {
                        // `$:` is the format-lines-per-page special scalar.
                        variableName.append(token.text);
                        parser.tokenIndex++;
                        return variableName.toString();
                    }
                    return prefix;
                }
                if (isTypeglob && token.text.equals("^") && nextToken.text.equals("=")) {
                    // `*^=` is a typeglob named `^` followed by `=`.  The
                    // caller split the lexer-produced ^= token so retain the
                    // punctuation name and leave assignment for infix parsing.
                    variableName.append(token.text);
                    parser.tokenIndex++;
                    return variableName.toString();
                }
                if (isFirstToken && token.type == LexerTokenType.NUMBER) {
                    // Numeric variables like $0, $1, and @0 are never package-qualified.
                    // In strings, "$0::Foo" is $0 followed by literal "::Foo".
                    // The number lexer also accepts underscores for numeric literals, but
                    // captures stop before an underscore: "$1_000" means $1 followed by
                    // the literal "_000", not a variable named $1_000.
                    int underscore = token.text.indexOf('_');
                    if (underscore >= 0) {
                        variableName.append(token.text, 0, underscore);
                        parser.tokens.set(parser.tokenIndex, LexerToken.of(token.type, token.text.substring(underscore)));
                    } else {
                        variableName.append(token.text);
                        parser.tokenIndex++;
                    }
                    return variableName.toString();
                }
                if (token.text.equals("$") && (nextToken.text.equals("$")
                        || nextToken.text.equals("{")
                        || nextToken.type == LexerTokenType.IDENTIFIER
                        || nextToken.type == LexerTokenType.NUMBER
                        || nextToken.text.equals("::"))) {
                    // `@$` can't be followed by `$`, `{`, `::`, name or number
                    // `@{${...}` should fall back to block parsing
                    return null;
                }
                if (token.text.equals("^") && nextToken.type == LexerTokenType.IDENTIFIER && (Character.isUpperCase(nextToken.text.charAt(0)) || nextToken.text.charAt(0) == '_')) {
                    // `$^` can be followed by an optional uppercase or underscore identifier: `$^A`, `${^_THING}`
                    //  ^A is control-A char(1), ^_ is char(31)
                    TokenUtils.consume(parser); // consume the ^
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parse $^ at token " + TokenUtils.peek(parser).text);
                    //  `$^LAST_FH` is parsed as `$^L` + `AST_FH`
                    //  `${^LAST_FH}` is parsed as `${^LAST_FH}`
                    String str = insideBraces
                            ? TokenUtils.consume(parser).text
                            : TokenUtils.consumeChar(parser);
                    variableName.append(Character.toString(str.charAt(0) - 'A' + 1)).append(str.substring(1));

                    return variableName.toString();
                }
                // Handle single quote as package separator (legacy Perl syntax)
                if (token.text.equals("'") && isSingleQuotePackageSeparator(parser, variableName)) {
                    // Perl only adds a BEGIN stash entry for this legacy syntax when the
                    // package segment uses non-ASCII identifiers (perl5_t/t/uni/package.t).
                    // Pure-ASCII segments like $main'a or $ABC'dyick must not (comp/package.t).
                    if (containsNonAsciiCodePoint(variableName)) {
                        GlobalVariable.ensureStashBeginStubForLegacyPackageSeparator(
                                parser.ctx.symbolTable.getCurrentPackage());
                    }
                    // Convert ' to :: for internal representation
                    variableName.append("::");
                    parser.tokenIndex++;

                    // Update token references. Do NOT skip whitespace here:
                    // in real perl, qualified names cannot contain whitespace
                    // around the separator. "$Foo' bar" is not "$Foo::bar".
                    token = parser.tokens.get(parser.tokenIndex);
                    nextToken = parser.tokens.get(parser.tokenIndex + 1);

                    // After ', only identifiers or another separator are allowed
                    if (token.type != LexerTokenType.IDENTIFIER && !token.text.equals("::") && !token.text.equals("'")) {
                        // Nothing valid follows ', so return what we have
                        return variableName.toString();
                    }
                    isFirstToken = false;
                    // Continue the loop to process the next token
                    continue;
                }

                if (token.text.equals("::")) {
                    // Handle :: specially
                    variableName.append(token.text);
                    parser.tokenIndex++;

                    // Do NOT skip whitespace after ::. In real perl, "$Foo:: bar"
                    // is parsed as the stash glob "$Foo::" followed by the bareword
                    // "bar"; whitespace breaks the qualified name. Specifically,
                    // "%Foo:: and 2" must tokenize as the stash hash %Foo:: followed
                    // by the low-precedence operator `and`, not as %Foo::and.
                    // Previously we skipped whitespace here and accidentally pulled
                    // the next keyword (and / or / not / xor / cmp / eq / ...) into
                    // the identifier, which broke e.g. the bundled Dumpvalue.pm
                    // (`and %overload:: and defined ...`) and any code path that
                    // required loading it (notably CPAN.pm's error reporter).

                    // Check what follows ::
                    token = parser.tokens.get(parser.tokenIndex);
                    nextToken = parser.tokens.get(parser.tokenIndex + 1);

                    // After ::, identifiers and numeric package segments are allowed,
                    // along with another separator.
                    // Note: Keywords CAN be valid identifier parts after :: (e.g., $Foo::and, &UNIVERSAL::isa)
                    // — but only when they are flush against ::, with no intervening whitespace.
                    if (token.type != LexerTokenType.IDENTIFIER
                            && token.type != LexerTokenType.NUMBER
                            && !token.text.equals("::") && !token.text.equals("'")) {
                        // Nothing valid follows ::, so return what we have
                        return variableName.toString();
                    }
                    isFirstToken = false;
                    // Continue the loop to process the next token
                    continue;
                }
                if (!(token.type == LexerTokenType.NUMBER)) {
                    // Not ::, not ', and not a number, so this is the end
                    // Validate STRING tokens to reject control characters
                    if (token.type == LexerTokenType.STRING) {
                        String id = token.text;
                        if (!id.isEmpty()) {
                            int cp = id.codePointAt(0);
                            // In byte source Perl retains its historical
                            // punctuation-named globals (for example $\xB6).
                            // Unicode identifier validation applies once the
                            // source is UTF-8 or the character is beyond a
                            // byte.
                            if ((utf8Enabled || cp > 0xFF)
                                    && cp != '_'
                                    && !UCharacter.hasBinaryProperty(cp, UProperty.XID_CONTINUE)) {
                                // The lexer keeps non-XID code points as a
                                // STRING token. Do not silently append one
                                // to an existing variable name: Perl points
                                // at that exact character, preserving the
                                // Unicode source prefix and column.
                                parser.throwUnrecognizedCharacter(parser.tokenIndex, id);
                            }
                            // Reject control characters (0x00-0x1F, 0x7F) and replacement char
                            if (cp < 32 || cp == 127 || cp == 0xFFFD) {
                                String hex = cp <= 255 ? String.format("\\x{%02X}", cp) : "\\x{" + Integer.toHexString(cp) + "}";
                                throw new PerlCompilerException("Unrecognized character " + hex + ";");
                            }
                        }
                    }

                    variableName.append(token.text);

                    // Check identifier length limit (Perl's limit is around 251 characters)
                    if (isIdentifierTooLong(variableName, isTypeglob)) {
                        parser.throwCleanError("Identifier too long");
                    }

                    parser.tokenIndex++;
                    return variableName.toString();
                }
            } else if (token.type == LexerTokenType.IDENTIFIER) {
                // Handle identifiers
                variableName.append(token.text);

                // Check identifier length limit (Perl's limit is around 251 characters)
                if (isIdentifierTooLong(variableName, isTypeglob)) {
                    parser.throwCleanError("Identifier too long");
                }

                // Check if the next token is a valid separator
                boolean hasDoubleColon = nextToken.text.equals("::");
                boolean hasSingleQuote = false;

                // Special variables can't be package-qualified (e.g., $_, $/, $\, etc.)
                // If we have a single-letter identifier that's a special variable, don't allow :: qualification
                if (isFirstToken && hasDoubleColon && token.text.length() == 1 && isSpecialVariable(token.text)) {
                    // Special variable - can't have package qualification
                    parser.tokenIndex++;
                    return variableName.toString();
                }

                if (nextToken.text.equals("'")) {
                    // Look ahead to see what follows the '
                    LexerToken afterQuote = parser.tokens.get(parser.tokenIndex + 2);
                    if (afterQuote.type == LexerTokenType.IDENTIFIER || afterQuote.type == LexerTokenType.NUMBER) {
                        hasSingleQuote = true;
                    }
                }

                if (!hasDoubleColon && !hasSingleQuote) {
                    parser.tokenIndex++;
                    return variableName.toString();
                }

                // :: or ' follows, so continue parsing
                parser.tokenIndex++;
                token = parser.tokens.get(parser.tokenIndex);
                nextToken = parser.tokens.get(parser.tokenIndex + 1);
                isFirstToken = false;
                continue;
            } else if (token.type == LexerTokenType.WHITESPACE || token.type == LexerTokenType.EOF || token.type == LexerTokenType.NEWLINE) {
                return variableName.toString();
            } else {
                // Any other token type ends the identifier
                return variableName.toString();
            }

            isFirstToken = false;

            // For NUMBER tokens that aren't first token
            if (token.type == LexerTokenType.NUMBER) {
                variableName.append(token.text);

                // Check identifier length limit (Perl's limit is around 251 characters)
                if (isIdentifierTooLong(variableName, isTypeglob)) {
                    parser.throwCleanError("Identifier too long");
                }

                if (nextToken.type == LexerTokenType.IDENTIFIER) {
                    // A numeric-leading package component is tokenized as a
                    // NUMBER followed by an IDENTIFIER (for example 100000f).
                    // Keep the suffix in the same qualified variable name.
                    parser.tokenIndex++;
                    token = parser.tokens.get(parser.tokenIndex);
                    nextToken = parser.tokens.get(parser.tokenIndex + 1);
                    continue;
                }

                if (!nextToken.text.equals("::") && !nextToken.text.equals("'")) {
                    parser.tokenIndex++;
                    return variableName.toString();
                }
            }

            parser.tokenIndex++;
            token = parser.tokens.get(parser.tokenIndex);
            nextToken = parser.tokens.get(parser.tokenIndex + 1);
        }
    }

    /**
     * Parses a subroutine identifier from the list of tokens.
     *
     * @param parser The parser object containing the tokens and current parsing state.
     * @return The parsed subroutine identifier as a String, or null if there is no valid identifier.
     */
    public static String parseSubroutineIdentifier(Parser parser) {
        return parseSubroutineIdentifier(parser, false, false);
    }

    /**
     * Parses a subroutine identifier, optionally leaving a trailing quote for
     * the caller to interpret as the start of an adjacent quoted argument.
     * Perl permits declarations such as {@code use overload'""' => ...}, while
     * the same quote remains an old-style package separator in names such as
     * {@code Foo'Bar}.
     *
     * @param parser The parser object containing the tokens and current parsing state.
     * @param allowTrailingQuoteDelimiter whether a quote not followed by an
     *                                    identifier may delimit the identifier
     * @return The parsed subroutine identifier as a String, or null if there is no valid identifier.
     */
    public static String parseSubroutineIdentifier(Parser parser, boolean allowTrailingQuoteDelimiter) {
        return parseSubroutineIdentifier(parser, allowTrailingQuoteDelimiter, false);
    }

    /**
     * Parses a subroutine identifier with caller-specific handling for an
     * invalid package component.  A bareword used by {@code require} follows
     * Perl's generic syntax-error diagnostic, while other parser contexts
     * retain the more useful qualified-name diagnostic.
     */
    public static String parseSubroutineIdentifier(
            Parser parser, boolean allowTrailingQuoteDelimiter, boolean requireSyntaxError) {
        // Skip any leading whitespace to find the start of the identifier
        parser.tokenIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        StringBuilder variableName = new StringBuilder();
        LexerToken token = parser.tokens.get(parser.tokenIndex);
        LexerToken nextToken = parser.tokens.get(parser.tokenIndex + 1);

        // Track if we're at the start of the identifier
        boolean isFirstToken = true;
        boolean apostrophePackageSeparator = parser.ctx.symbolTable
                .isFeatureCategoryEnabled("apostrophe_as_package_separator");

        // A leading quote is the deprecated package separator before the first
        // component, not an empty `main` package component.  Thus
        // `sub 'Hello'_he_said` declares `Hello::_he_said`.
        if (isFirstToken && token.text.equals("'") && apostrophePackageSeparator) {
            parser.tokenIndex++;
            token = parser.tokens.get(parser.tokenIndex);
            nextToken = parser.tokens.get(parser.tokenIndex + 1);
            isFirstToken = false;  // We've consumed the leading '
            // Continue to parse the rest
        } else if (isFirstToken && token.text.equals("'")) {
            // With the compatibility feature disabled, leave the quote for
            // ordinary expression parsing.  It may begin a quote, rather
            // than silently manufacturing a legacy package component.
            return null;
        }

        // Numbers are not allowed at the very beginning (unless after a leading ' or ::)
        if (isFirstToken && token.type == LexerTokenType.NUMBER) {
            return null;
        }

        while (true) {
            // Check for various token types that can form part of a subroutine identifier
            if (token.type == LexerTokenType.WHITESPACE || token.type == LexerTokenType.EOF ||
                    token.type == LexerTokenType.NEWLINE ||
                    (token.type == LexerTokenType.OPERATOR && !token.text.equals("::") && !token.text.equals("'"))) {
                return variableName.toString();
            }

            // Handle single quote as package separator in subroutine names
            if (token.text.equals("'") && variableName.length() > 0) {
                if (!apostrophePackageSeparator) {
                    return variableName.toString();
                }
                // Check if next token can continue the identifier
                if (nextToken.type == LexerTokenType.IDENTIFIER || nextToken.type == LexerTokenType.NUMBER) {
                    // Convert ' to :: for internal representation
                    variableName.append("::");
                    parser.tokenIndex++;
                    token = parser.tokens.get(parser.tokenIndex);
                    nextToken = parser.tokens.get(parser.tokenIndex + 1);
                    continue;
                } else {
                    // Single quote not followed by valid identifier part
                    return variableName.toString();
                }
            }

            // Append the current token
            variableName.append(token.text);

            // Mark that we're no longer at the first token
            if (isFirstToken) {
                isFirstToken = false;
            }

            // If this is a :: operator, continue to next token
            if (token.text.equals("::")) {
                parser.tokenIndex++;
                token = parser.tokens.get(parser.tokenIndex);
                nextToken = parser.tokens.get(parser.tokenIndex + 1);

                // Validate that what follows :: is a valid identifier start
                // Allow EOF or closing tokens for package names that end with ::
                if (token.type != LexerTokenType.IDENTIFIER && token.type != LexerTokenType.NUMBER &&
                        !token.text.equals("'") && !token.text.equals("::") && !token.text.equals("->") &&
                        token.type != LexerTokenType.EOF &&
                        token.type != LexerTokenType.NEWLINE && token.type != LexerTokenType.WHITESPACE &&
                        !(token.type == LexerTokenType.OPERATOR && (token.text.equals("(") || token.text.equals("}") || token.text.equals(";") || token.text.equals("=") || token.text.equals(")") || token.text.equals(",") || token.text.equals("]")))) {
                    // Bad name after ::
                    // The separator was appended before validation.  Reusing it
                    // here avoids reporting Foo:::: for the source Foo::$bar.
                    parser.throwCleanError(requireSyntaxError
                            ? "syntax error"
                            : "Bad name after " + variableName);
                }
                continue;
            }

            // If current token is IDENTIFIER or NUMBER
            if (token.type == LexerTokenType.IDENTIFIER || token.type == LexerTokenType.NUMBER) {
                // If next token is :: or ', continue parsing
                if (nextToken.text.equals("::")) {
                    parser.tokenIndex++;
                    token = parser.tokens.get(parser.tokenIndex);
                    nextToken = parser.tokens.get(parser.tokenIndex + 1);
                    continue;
                }

                if (nextToken.text.equals("'")) {
                    if (!apostrophePackageSeparator) {
                        parser.tokenIndex++;
                        return variableName.toString();
                    }
                    // Look ahead to see what follows the '
                    LexerToken afterQuote = parser.tokens.get(parser.tokenIndex + 2);
                    if (afterQuote.type == LexerTokenType.IDENTIFIER || afterQuote.type == LexerTokenType.NUMBER) {
                        // ' is a package separator, continue parsing
                        parser.tokenIndex++;
                        token = parser.tokens.get(parser.tokenIndex);
                        nextToken = parser.tokens.get(parser.tokenIndex + 1);
                        continue;
                    } else if (allowTrailingQuoteDelimiter) {
                        // The caller owns the adjacent quote as the beginning
                        // of a quoted argument (for example overload'""').
                        parser.tokenIndex++;
                        return variableName.toString();
                    } else {
                        // Bad name after '
                        parser.throwCleanError("Bad name after " + variableName + "'");
                    }
                }

                // If current token is NUMBER and next token is IDENTIFIER (like "5" followed by "p_4p1s")
                // This handles cases where an identifier segment after :: starts with a number
                if (token.type == LexerTokenType.NUMBER && nextToken.type == LexerTokenType.IDENTIFIER) {
                    parser.tokenIndex++;
                    token = parser.tokens.get(parser.tokenIndex);
                    nextToken = parser.tokens.get(parser.tokenIndex + 1);
                    continue;  // Continue to append the IDENTIFIER part
                }

                // Otherwise, we've reached the end of the identifier
                parser.tokenIndex++;
                return variableName.toString();
            }

            parser.tokenIndex++;
            token = parser.tokens.get(parser.tokenIndex);
            nextToken = parser.tokens.get(parser.tokenIndex + 1);
        }
    }

    static void validateIdentifier(Parser parser, String varName, int startIndex) {
        if (varName.startsWith("0") && varName.length() > 1) {
            parser.throwCleanError("Numeric variables with more than one digit may not start with '0'");
        }

        // Check for non-ASCII characters in variable names under 'no utf8'
        if (!parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_UTF8)) {
            // Under 'no utf8', perl5 still accepts valid Unicode identifiers when the source is
            // already Unicode (e.g. eval() of a UTF-8 string). What must be rejected are invalid
            // sequences that decode to U+FFFD (replacement character).
            if (varName.length() > 1 && varName.indexOf('\uFFFD') >= 0) {
                parser.tokenIndex = startIndex;
                int lastCp = varName.codePointBefore(varName.length());
                parser.throwError("Unrecognized character \\x{" + Integer.toHexString(lastCp) + "}");
            }
        }
    }
}
