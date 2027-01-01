package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.frontend.analysis.CvOptree;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.ArrayList;
import java.util.List;

import static org.perlonjava.frontend.parser.ParsePrimary.parsePrimary;
import static org.perlonjava.frontend.parser.ParserNodeUtils.atUnderscore;
import static org.perlonjava.frontend.parser.TokenUtils.peek;

/**
 * Parser for Perl variables with sigils ($, @, %, &, *).
 *
 * <p>This class handles the parsing of Perl variables including:
 * <ul>
 *   <li>Simple variables: {@code $var}, {@code @array}, {@code %hash}</li>
 *   <li>Braced variables: {@code ${var}}, {@code @{array}}</li>
 *   <li>Array/hash access: {@code $array[0]}, {@code $hash{key}}</li>
 *   <li>Dereferencing: {@code $ref->[0]}, {@code $ref->{key}}</li>
 *   <li>Typeglobs: {@code *name}</li>
 *   <li>Code references: {@code &sub}</li>
 *   <li>Class field access: automatic transformation of {@code $field} to {@code $self->{field}} in methods</li>
 * </ul>
 *
 * <p>The parser also handles special cases like:
 * <ul>
 *   <li>Special variables: {@code $@}, {@code $_}, {@code $!}, etc.</li>
 *   <li>Regex variables: {@code $1}, {@code $2}, etc.</li>
 *   <li>Array size: {@code $#array}</li>
 *   <li>Package-qualified names: {@code $Package::var}</li>
 * </ul>
 */
public class Variable {

    /**
     * Check if a field exists in the current class or any parent class.
     * Uses both the local symbol table (for current class) and the global
     * FieldRegistry (for parent classes that have been parsed).
     *
     * @param parser    The parser instance
     * @param fieldName The name of the field to check (without sigil)
     * @return true if the field exists in the class hierarchy
     */
    public static boolean isFieldInClassHierarchy(Parser parser, String fieldName) {
        // Get the current package/class name
        String currentClass = parser.ctx.symbolTable.getCurrentPackage();

        // First check field in current class via symbol table
        // Use getVariableIndex (not InCurrentScope) to search all parent scopes
        // Fields are in the class scope, methods create inner scopes
        String fieldSymbol = "field:" + fieldName;
        if (parser.ctx.symbolTable.getVariableIndex(fieldSymbol) != -1) {
            return true;
        }

        // Check if we're in a class (not just a regular package)
        if (!parser.ctx.symbolTable.currentPackageIsClass()) {
            return false;
        }

        // Check the global FieldRegistry for inherited fields
        // This works when parent classes were parsed before child classes
        return FieldRegistry.hasFieldInHierarchy(currentClass, fieldName);
    }

    /**
     * Parses a variable from the given lexer token.
     *
     * <p>This is the main entry point for parsing Perl variables. It handles various forms:
     * <ul>
     *   <li>Simple variables: {@code $var}, {@code @array}, {@code %hash}</li>
     *   <li>Braced forms: {@code ${expr}}, {@code @{expr}}, {@code %{expr}}</li>
     *   <li>Dereferencing: {@code $$ref}, {@code @$ref}, {@code %$ref}</li>
     *   <li>Special cases: {@code $#array} (array size), {@code $#[...]} (empty string)</li>
     *   <li>Class fields: automatic transformation in method context</li>
     * </ul>
     *
     * <p>The method also handles special parsing rules:
     * <ul>
     *   <li>Validates variable names according to Perl rules</li>
     *   <li>Checks for syntax errors (e.g., parentheses after non-sub variables)</li>
     *   <li>Vivifies typeglobs when using {@code *name} syntax</li>
     *   <li>Transforms field access to {@code $self->{field}} in class methods</li>
     * </ul>
     *
     * @param parser the parser instance containing the current parsing state
     * @param sigil  The sigil that starts the variable ($, @, %, &, *, or $#)
     * @return The parsed variable node (OperatorNode, BinaryOperatorNode, or other AST node)
     * @throws PerlCompilerException If there is a syntax error during parsing
     */
    public static Node parseVariable(Parser parser, String sigil) {
        Node operand;
        int nextTokIdx = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        LexerToken nextToken = nextTokIdx < parser.tokens.size()
                ? parser.tokens.get(nextTokIdx)
                : new LexerToken(LexerTokenType.EOF, "");

        // In a typeglob position, `*^=` is the special glob `*^` followed
        // by assignment.  The lexer quite reasonably maximizes the latter
        // two characters as the ^= operator, so recover the contextual
        // split before identifier parsing consumes the special variable.
        if (sigil.equals("*") && nextToken.text.equals("^=")) {
            parser.tokens.set(nextTokIdx, LexerToken.of(LexerTokenType.OPERATOR, "^"));
            parser.tokens.add(nextTokIdx + 1, LexerToken.of(LexerTokenType.OPERATOR, "="));
        }

        // Special case 1: $${...} - nested scalar dereference
        // Example: $${ref} means dereference $ref to get a scalar reference, then dereference that
        int nextNonWsIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        LexerToken nextNonWsToken = nextNonWsIndex < parser.tokens.size()
                ? parser.tokens.get(nextNonWsIndex)
                : new LexerToken(LexerTokenType.EOF, "");
        if (nextNonWsToken.text.equals("$")) {
            // Check if we have ${...} pattern
            if (nextNonWsIndex + 1 < parser.tokens.size() && parser.tokens.get(nextNonWsIndex + 1).text.equals("{")) {
                // This is ${...}, parse as dereference of ${...}
                // Don't consume the $ token, let it be parsed as part of the variable
                operand = parser.parseExpression(parser.getPrecedence("$") + 1);
                return new OperatorNode(sigil, operand, parser.tokenIndex);
            }
        }

        // Special case 2: $#[...] - deprecated syntax that returns empty string
        // This is mentioned in t/base/lex.t as a special edge case
        if (sigil.equals("$#") && nextNonWsToken.text.equals("[")) {
            // This is $#[...] which is mentioned in t/base/lex.t and it returns an empty string
            parsePrimary(parser);
            return new StringNode("", parser.tokenIndex);
        }

        // `$#{@{...}}` is the last-index operator applied to a braced array
        // dereference. Do not treat the `{` as hash access on a variable
        // named `@`; parse the array expression as the operand of `$#`.
        if (sigil.equals("$#") && nextNonWsToken.text.equals("{")) {
            int contentIndex = Whitespace.skipWhitespace(parser, nextNonWsIndex + 1, parser.tokens);
            if (contentIndex < parser.tokens.size()
                    && parser.tokens.get(contentIndex).text.equals("@")) {
                parser.tokenIndex = nextNonWsIndex;
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
                Node arrayExpression = parser.parseExpression(0);
                if (!TokenUtils.peek(parser).text.equals("}")) {
                    parser.throwError("Missing closing brace in $# array expression");
                }
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                return new OperatorNode("$#", arrayExpression, parser.tokenIndex);
            }
        }

        // `%;` is Perl's punctuation-named hash. In a reference operand,
        // expression parsing otherwise treats the semicolon as an attempted
        // variable name and strict-vars validation rejects it. Keep this
        // spelling on the ordinary global-hash path, which is also used by
        // `%!`, `%+`, and similar punctuation variables.
        if (sigil.equals("%") && nextNonWsToken.type == LexerTokenType.OPERATOR
                && nextNonWsToken.text.equals(";") && nextNonWsIndex == parser.tokenIndex) {
            parser.tokenIndex++;
            String fullName = NameNormalizer.normalizeVariableName(";",
                    parser.ctx.symbolTable.getCurrentPackage());
            GlobalVariable.declareGlobalHash(fullName);
            return new OperatorNode("%", new IdentifierNode(";", parser.tokenIndex), parser.tokenIndex);
        }

        // Special case 3: ${...}, @{...}, %{...} - braced variable forms
        // PRE-CHECK: If next token is '{', skip identifier parsing and go directly to parseBracedVariable
        // This avoids backtracking and heredoc processing issues
        if (nextToken.text.equals("{")) {
            return parseBracedVariable(parser, sigil, false);
        }

        // Detect bare $# (no array name follows) — deprecated since Perl 5.30
        if (sigil.equals("$#")) {
            LexerToken afterSigil = nextNonWsToken;
            if (afterSigil.type == LexerTokenType.NUMBER
                    || afterSigil.type != LexerTokenType.IDENTIFIER
                    && !afterSigil.text.equals("{")
                    && !afterSigil.text.equals("[")
                    && !afterSigil.text.equals("$")
                    && !afterSigil.text.equals("'")
                    && !afterSigil.text.equals("+")
                    && !afterSigil.text.equals("-")
                    && !afterSigil.text.equals("^")) {
                parser.throwCleanError("$# is no longer supported as of Perl 5.30");
            }
        }

        // Normal variable parsing: try to parse an identifier
        // Store the current position before parsing the identifier
        int startIndex = parser.tokenIndex;

        // In Perl's legacy @ '_ spelling, whitespace is ignored around the
        // apostrophe and the result is the special argument array @_ (not a
        // package-qualified @main::_ variable).
        if (sigil.equals("@") && nextNonWsToken.text.equals("'")
                && nextNonWsIndex + 1 < parser.tokens.size()
                && parser.tokens.get(nextNonWsIndex + 1).type == LexerTokenType.IDENTIFIER
                && parser.tokens.get(nextNonWsIndex + 1).text.equals("_")) {
            parser.tokenIndex = nextNonWsIndex + 1;
        }

        String varName = IdentifierParser.parseComplexIdentifier(parser, sigil.equals("*"));
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Parsing variable: " + varName);

        if (varName != null) {
            if (varName.isEmpty()) {
                if (parser.parsingPrototypeOperator != null) {
                    parser.throwError("Not enough arguments for "
                            + parser.parsingPrototypeOperator);
                }
                parser.throwError("syntax error");
            }
            IdentifierParser.validateIdentifier(parser, varName, startIndex);

            // An explicit reference to a package's legacy %FIELDS hash is
            // enough to make it the field table for typed lexical checks.
            // Parsing happens before the statement can vivify the hash at
            // runtime, so retain that declaration for following dereferences.
            if (sigil.equals("%") && varName.equals("FIELDS")) {
                String fullName = NameNormalizer.normalizeVariableName(
                        varName, parser.ctx.symbolTable.getCurrentPackage());
                GlobalVariable.declareGlobalHash(fullName);
            }

            // Variable name is valid.
            // Check for illegal characters after a variable
            if (!parser.parsingForLoopVariable && !parser.parsingIndirectObject
                    && peek(parser).text.equals("(") && !sigil.equals("&")
                    // Config.pm documents the historical `$Config(sh)`
                    // spelling.  It is equivalent to `$Config{sh}` and is
                    // still used by pure-Perl Makefile.PL generators.
                    && !sigil.equals("$") && !varName.equals("Config")) {
                // Parentheses are only allowed after a variable in specific cases:
                // - `for my $v (...`
                // - `&name(...`
                // - `obj->$name(...`
                parser.throwError("syntax error");
            }

            // Typeglob vivification: *name creates a glob entry if it doesn't exist
            // This is important for distinguishing file handles from barewords
            if (sigil.equals("*")) {
                // Vivify the GLOB if it doesn't exist yet
                // This helps distinguish between file handles and other barewords
                String fullName = NameNormalizer.normalizeVariableName(varName, parser.ctx.symbolTable.getCurrentPackage());
                // A named typeglob is installed while its compilation unit is
                // parsed, even when its assignment is guarded by a condition
                // that will be false at runtime.  The debugger tests this
                // distinction for *DB::DB before the main program executes.
                GlobalVariable.markGlobAssigned(fullName);
                GlobalVariable.getGlobalIO(fullName);
            }

            // ===== CLASS FIELD TRANSFORMATION =====
            // In Perl's class system (use feature 'class'), field variables are automatically
            // transformed to access $self->{field} when used inside methods.
            //
            // Example:
            //   class Point {
            //     field $x;
            //     method move($dx) {
            //       $x += $dx;  # Automatically becomes: $self->{x} += $dx
            //     }
            //   }
            //
            // Transformation rules:
            // 1. Only applies inside methods (not in regular subs or package code)
            // 2. Only if the field exists in the current class or parent classes
            // 3. Only if not shadowed by a local variable (my/our/state)
            //
            // Transformation by sigil:
            // - $field  -> $self->{field}        (scalar field access)
            // - @field  -> @{$self->{field}}     (array field dereference)
            // - %field  -> %{$self->{field}}     (hash field dereference)

            String localVar = sigil + varName;

            // Fields are lexically visible while their class body is parsed,
            // including within nested class declarations.  They are not,
            // however, ordinary lexicals: Perl permits them only in methods,
            // ADJUST blocks, and field initializers of their own class (or a
            // subclass).  Diagnose an attempted use before ordinary strict
            // variable handling can turn it into a package global.
            SymbolTable.SymbolEntry fieldEntry = parser.ctx.symbolTable.getSymbolEntry("field:" + varName);
            String fieldOwner = fieldEntry == null ? null : fieldEntry.perlPackage();
            SymbolTable.SymbolEntry variableEntry = parser.ctx.symbolTable.getSymbolEntry(localVar);
            boolean isUnshadowedField = fieldEntry != null
                    && "field".equals(fieldEntry.decl())
                    && (variableEntry == null || "field".equals(variableEntry.decl()));
            if (isUnshadowedField) {
                String currentClass = parser.ctx.symbolTable.getCurrentPackage();
                if (!parser.isInMethod) {
                    throw PerlCompilerException.withSourceLocation(startIndex,
                            "Field " + sigil + varName + " is not accessible outside a method",
                            parser.ctx.errorUtil);
                }
                if (!FieldRegistry.isClassOrAncestor(currentClass, fieldOwner)) {
                    throw PerlCompilerException.withSourceLocation(startIndex,
                            "Field " + sigil + varName + " of \"" + fieldOwner
                                    + "\" is not accessible in a method of \"" + currentClass + "\"",
                            parser.ctx.errorUtil);
                }
            }

            // Check if this is an unshadowed field in the current class or a
            // parent class. Lexical declarations in enclosing method scopes
            // (including signature parameters) shadow fields just like
            // declarations in the current block. Field declarations remain
            // visible from the class scope and do not shadow themselves.

            if (parser.isInMethod
                    && isFieldInClassHierarchy(parser, varName)
                    && isUnshadowedField) {
                // This is a field and not shadowed by a local variable
                // Transform field access based on sigil type

                // Create $self variable reference
                OperatorNode selfVar = new OperatorNode("$",
                        new IdentifierNode("self", parser.tokenIndex), parser.tokenIndex);

                // Create hash subscript for field access: {fieldname}
                List<Node> keyList = new ArrayList<>();
                keyList.add(new StringNode(
                        FieldRegistry.fieldStorageName(fieldOwner, sigil, varName), parser.tokenIndex));
                HashLiteralNode hashSubscript = new HashLiteralNode(keyList, parser.tokenIndex);

                // Create $self->{fieldname} access
                Node fieldAccess = new BinaryOperatorNode("->", selfVar, hashSubscript, parser.tokenIndex);

                // For array and hash fields, we need to dereference the reference
                // because fields are stored as references in the object hash
                if (sigil.equals("@") || sigil.equals("%")) {
                    // @field becomes @{$self->{field}}
                    // %field becomes %{$self->{field}}
                    return new OperatorNode(sigil, fieldAccess, parser.tokenIndex);
                } else {
                    // Scalar fields: $field becomes $self->{field}
                    return fieldAccess;
                }
            }

            // Diagnose undeclared strict variables while parsing.  This must
            // also cover file-level code: a later syntax error prevents code
            // generation, which otherwise hides Perl's earlier strict-vars
            // diagnostic.
            checkStrictVarsAtParseTime(parser, sigil, varName, false);
            materializeImplicitPackageAggregate(parser, sigil, varName, followingVariableToken(parser));

            SymbolTable.SymbolEntry lexicalExport = getLexicalExportEntry(parser, sigil, varName);
            if (lexicalExport != null) {
                String qualifiedName = lexicalExport.perlPackage() + "::" + varName;
                OperatorNode result = new OperatorNode(sigil,
                        new IdentifierNode(qualifiedName, parser.tokenIndex), parser.tokenIndex);
                if (sigil.equals("*")) {
                    result.setAnnotation("explicitGlobDereference", true);
                }
                return result;
            }

            // Normal variable: create a simple variable reference node
            OperatorNode result = new OperatorNode(sigil,
                    new IdentifierNode(varName, parser.tokenIndex), parser.tokenIndex);
            if (parser.baseLineNumber <= 0) {
                attachLexicalSource(parser, result, sigil, varName, nextNonWsIndex, 0);
            }
            SymbolTable.SymbolEntry ourBinding = parser.ctx.symbolTable.getSymbolEntry(sigil + varName);
            if (ourBinding != null && "our".equals(ourBinding.decl())) {
                // Preserve the package alias on a parsed `our` reference. Some
                // declaration initializers are emitted in a separate context
                // before the declaration's symbol-table scope is active.
                result.setAnnotation("ourPackage", ourBinding.perlPackage());
            }
            if (sigil.equals("*")) {
                result.setAnnotation("explicitGlobDereference", true);
            }
            return result;
        } else if (peek(parser).text.equals("{")) {
            // Handle curly brackets - use parseBracedVariable instead of parseBlock
            return parseBracedVariable(parser, sigil, false);
        }

        // Not a variable name, not a block. This could be a dereference like @$a
        // Parse the expression with the appropriate precedence
        operand = parser.parseExpression(parser.getPrecedence("$") + 1);
        if ((sigil.equals("@") || sigil.equals("%") || sigil.equals("&"))
                && operand instanceof OperatorNode dereference
                && dereference.operator.equals("$")
                && dereference.operand instanceof IdentifierNode identifier) {
            // Code generation normally diagnoses an undeclared scalar used as
            // a dereference.  If a later syntax error aborts parsing first,
            // however, Perl still reports the strict-vars error (for example
            // `splice @$arr, 3 1`).  Check this compact dereference form now so
            // the useful diagnostic is not replaced by a bare syntax error.
            checkStrictVarsAtParseTime(parser, "$", identifier.name, false);
        }
        return new OperatorNode(sigil, operand, parser.tokenIndex);
    }

    private static String followingVariableToken(Parser parser) {
        int index = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        return index < parser.tokens.size() ? parser.tokens.get(index).text : "";
    }

    private static String variableStorageSigil(String sigil, String next) {
        if (sigil.equals("$#") || (sigil.equals("$") || sigil.equals("%")) && next.equals("[")) {
            return "@";
        }
        if ((sigil.equals("$") || sigil.equals("@")) && next.equals("{")) {
            return "%";
        }
        return sigil;
    }

    private static void materializeImplicitPackageAggregate(
            Parser parser, String sigil, String name, String next) {
        if (parser.parsingDeclaration || name.isEmpty() || name.endsWith("::")) return;
        int first = name.codePointAt(0);
        if (first != '_' && !Character.isLetter(first) && !name.startsWith("::")) return;
        String storageSigil = variableStorageSigil(sigil, next);
        if (!storageSigil.equals("@") && !storageSigil.equals("%")) return;
        if (storageSigil.equals("@") && name.equals("_")) return;
        var symbols = parser.ctx.symbolTable;
        if (symbols.getSymbolEntry(storageSigil + name) != null) return;

        String qualifiedName = NameNormalizer.normalizeVariableName(name, symbols.getCurrentPackage());
        if (storageSigil.equals("@")) {
            GlobalVariable.materializeImplicitArray(qualifiedName);
        } else {
            GlobalVariable.materializeImplicitHash(qualifiedName);
        }
    }

    static void attachLexicalSource(Parser parser, OperatorNode node, String sigil, String name,
                                    int sourceToken, int offsetInToken) {
        if (name.isEmpty() || sourceToken < 0 || name.contains("::")) return;
        String padSigil = variableStorageSigil(sigil, followingVariableToken(parser));
        if (!(padSigil.equals("$") || padSigil.equals("@") || padSigil.equals("%"))) return;
        String lexical = padSigil + name;
        SymbolTable.SymbolEntry binding = parser.ctx.symbolTable.getSymbolEntry(lexical);
        if (binding != null && binding.ast() != null
                && ("my".equals(binding.decl()) || "state".equals(binding.decl()))) {
            node.setAnnotation("lexicalSource", new CvOptree.LexicalOccurrence(
                    lexical, sourceToken, offsetInToken, binding.ast().getIndex()));
        }
    }

    private static SymbolTable.SymbolEntry getLexicalExportEntry(Parser parser, String sigil, String varName) {
        SymbolTable.SymbolEntry entry = parser.ctx.symbolTable.getSymbolEntry(sigil + varName);
        if (isLexicalExportEntry(entry)) {
            return entry;
        }

        int peekIdx = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        String nextText = peekIdx < parser.tokens.size() ? parser.tokens.get(peekIdx).text : "";

        if (sigil.equals("$")) {
            if (nextText.equals("{")) {
                entry = parser.ctx.symbolTable.getSymbolEntry("%" + varName);
                if (isLexicalExportEntry(entry)) {
                    return entry;
                }
            } else if (nextText.equals("[")) {
                entry = parser.ctx.symbolTable.getSymbolEntry("@" + varName);
                if (isLexicalExportEntry(entry)) {
                    return entry;
                }
            }
        } else if (sigil.equals("@") && nextText.equals("{")) {
            entry = parser.ctx.symbolTable.getSymbolEntry("%" + varName);
            if (isLexicalExportEntry(entry)) {
                return entry;
            }
        }

        return null;
    }

    private static boolean isLexicalExportEntry(SymbolTable.SymbolEntry entry) {
        return entry != null
                && "our".equals(entry.decl())
                && entry.perlPackage() != null
                && entry.perlPackage().startsWith("PerlOnJava::_LEXICAL_EXPORT_");
    }

    /**
     * Check strict vars at parse time for an unqualified variable.
     * This catches undeclared variables inside lazily-compiled named sub bodies
     * that would otherwise only be detected at call time (or never).
     * Mirrors the exemption logic from EmitVariable.java and BytecodeCompiler.java.
     */
    private static void checkStrictVarsAtParseTime(Parser parser, String sigil, String varName) {
        checkStrictVarsAtParseTime(parser, sigil, varName, true);
    }

    private static void checkStrictVarsAtParseTime(
            Parser parser, String sigil, String varName, boolean lazySubroutinesOnly) {
        // Only check $, @, % sigils (not *, &, $#)
        if (!sigil.equals("$") && !sigil.equals("@") && !sigil.equals("%")) return;

        // Skip when parsing a my/our/state declaration — the variable is being declared
        if (parser.parsingDeclaration) return;

        // Only apply inside named subroutine bodies.  Named subs are compiled
        // lazily, so the existing code-generation strict check never fires at
        // compile time for them.  All other contexts (file-level, anonymous
        // subs, eval STRING) are handled correctly by the code-generation check.
        if (lazySubroutinesOnly) {
            if (!parser.ctx.symbolTable.isInSubroutineBody() && !parser.isInFieldInitializer) return;
            String currentSub = parser.ctx.symbolTable.getCurrentSubroutine();
            if (!parser.isInFieldInitializer && (currentSub == null || currentSub.isEmpty())) return;
        }

        // Check if strict vars is enabled in the current scope
        if (!parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_STRICT_VARS)) return;

        // Variable declared lexically (my, our, state) — always allowed
        if (parser.ctx.symbolTable.getSymbolEntry(sigil + varName) != null) return;

        // For $name{...} (hash element) or $name[...] (array element), check the
        // container variable too: $hash{key} is valid if %hash is declared,
        // and $array[0] is valid if @array is declared.
        // Similarly, @name{...} is a hash slice (valid if %name is declared).
        if (sigil.equals("$") || sigil.equals("@")) {
            int peekIdx = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
            if (peekIdx < parser.tokens.size()) {
                String nextText = parser.tokens.get(peekIdx).text;
                if (nextText.equals("{") && parser.ctx.symbolTable.getSymbolEntry("%" + varName) != null) return;
                if (nextText.equals("[") && parser.ctx.symbolTable.getSymbolEntry("@" + varName) != null) return;
            }
        }

        // Qualified names (Pkg::var) — always allowed
        if (varName.contains("::")) return;

        // Numeric array/hash names and regex capture variables ($1, $2, ...)
        // are exempt from strict vars.  In particular, @0 is valid as the
        // indirect-method argument in `E { 0; readline @0 }`.
        if (ScalarUtils.isInteger(varName)
                && (!sigil.equals("$") || !varName.startsWith("0"))) return;

        // A malformed sigil sequence has its own parser diagnostic; do not
        // replace it with a strict-vars error while recovering the statement.
        if (varName.startsWith("$") || varName.startsWith("@") || varName.startsWith("%")) return;

        // Sort variables $a and $b
        if (sigil.equals("$") && (varName.equals("a") || varName.equals("b"))) return;

        // Built-in special length-one vars ($_, $!, $;, $0, etc.)
        if (sigil.equals("$") && varName.length() == 1 && !Character.isLetter(varName.charAt(0))) return;

        // Built-in special scalar vars (${^GLOBAL_PHASE}, $ARGV, $STDIN, etc.)
        if (sigil.equals("$") && !varName.isEmpty() && varName.charAt(0) < 32) return;
        if (sigil.equals("$") && (varName.equals("ARGV") || varName.equals("ARGVOUT")
                || varName.equals("ENV") || varName.equals("INC") || varName.equals("SIG")
                || varName.equals("STDIN") || varName.equals("STDOUT") || varName.equals("STDERR"))) return;

        // Built-in special container vars (%ARGV, %ENV, %SIG, @ARGV, @INC, etc.)
        if (sigil.equals("%") && (varName.equals("ARGV") || varName.equals("SIG") || varName.equals("ENV")
                || varName.equals("INC") || varName.equals("+") || varName.equals("-")
                || varName.equals("_") || varName.equals("~"))) return;
        if (sigil.equals("@") && (varName.equals("ARGV") || varName.equals("INC")
                || varName.equals("_") || varName.equals("F") || varName.equals("!"))) return;

        // Non-ASCII length-1 scalars under 'no utf8' (Latin-1 range)
        if (sigil.equals("$") && varName.length() == 1) {
            char c = varName.charAt(0);
            if (c > 127 && c <= 255
                    && !parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_UTF8)) return;
        }

        // Check if variable already exists in the global registry (from use vars, etc.)
        String normalizedName = NameNormalizer.normalizeVariableName(
                varName, parser.ctx.symbolTable.getCurrentPackage());
        boolean existsGlobally = false;
        if (sigil.equals("$")) {
            // Perl's strict vars accepts an unqualified package scalar only when it was
            // imported; an existing container alone (e.g. from another scope's `our`) is not enough.
            existsGlobally = GlobalVariable.isDeclaredGlobalVariable(normalizedName);
            // For $hash{...} and $array[...], also check global container
            if (!existsGlobally) {
                int peekIdx = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
                if (peekIdx < parser.tokens.size()) {
                    String nextText = parser.tokens.get(peekIdx).text;
                    if (nextText.equals("{")
                            && GlobalVariable.isAccessibleGlobalHashUnderStrictVars(normalizedName)) existsGlobally = true;
                    if (nextText.equals("[")
                            && GlobalVariable.isAccessibleGlobalArrayUnderStrictVars(normalizedName)) existsGlobally = true;
                }
            }
        } else if (sigil.equals("@")) {
            existsGlobally = GlobalVariable.isAccessibleGlobalArrayUnderStrictVars(normalizedName);
            // For @hash{...} (hash slice), also check global hash
            if (!existsGlobally) {
                int peekIdx = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
                if (peekIdx < parser.tokens.size()) {
                    String nextText = parser.tokens.get(peekIdx).text;
                    if (nextText.equals("{")
                            && GlobalVariable.isAccessibleGlobalHashUnderStrictVars(normalizedName)) existsGlobally = true;
                }
            }
        } else if (sigil.equals("%") && !normalizedName.endsWith("::"))
            existsGlobally = GlobalVariable.isAccessibleGlobalHashUnderStrictVars(normalizedName);

        // Single-letter scalars ($A-$Z) bypass strict only if explicitly declared
        // (via use vars or Exporter import), not if merely auto-vivified under 'no strict'.
        // Exception: $A[...] accessing declared @A, or $A{...} accessing declared %A,
        // should NOT be rejected — the variable refers to the container, not scalar $A.
        if (sigil.equals("$") && varName.length() == 1
                && Character.isLetter(varName.charAt(0))
                && !varName.equals("a") && !varName.equals("b")) {
            boolean isContainerAccess = false;
            int peekIdx = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
            if (peekIdx < parser.tokens.size()) {
                String nextText = parser.tokens.get(peekIdx).text;
                if (nextText.equals("[")
                        && GlobalVariable.isAccessibleGlobalArrayUnderStrictVars(normalizedName)) isContainerAccess = true;
                if (nextText.equals("{")
                        && GlobalVariable.isAccessibleGlobalHashUnderStrictVars(normalizedName)) isContainerAccess = true;
            }
            if (!isContainerAccess && !GlobalVariable.isDeclaredGlobalVariable(normalizedName)) {
                existsGlobally = false;
            }
        }

        // Under strict vars, Perl reports a misc warning when an undeclared
        // scalar has the same name as an imported subroutine. This warning is
        // emitted while compiling eval STRING, so route it through WarnDie to
        // honor the caller's localized __WARN__ handler.
        if (sigil.equals("$")
                && !existsGlobally
                && GlobalVariable.isGlobalCodeRefDefined(normalizedName)
                && WarningFlags.ckWarnForScope(parser.ctx.symbolTable, "misc")) {
            RuntimeScalar location = new RuntimeScalar(
                    parser.ctx.errorUtil.warningLocation(parser.tokenIndex));
            RuntimeScalar notImported = new RuntimeScalar(
                    "Variable \"$" + varName + "\" is not imported");
            if (parser.ctx.symbolTable.isFatalWarningCategory("misc")) {
                WarnDie.die(notImported, location);
            } else {
                WarnDie.warn(notImported, location);
            }

            RuntimeScalar suggestion = new RuntimeScalar(
                    "\t(Did you mean &" + varName + " instead?)");
            if (parser.ctx.symbolTable.isFatalWarningCategory("misc")) {
                WarnDie.die(suggestion, new RuntimeScalar());
            } else {
                WarnDie.warn(suggestion, new RuntimeScalar());
            }
        }

        if (existsGlobally) return;

        // File-level parsing must continue after a strict-vars failure: Perl
        // reports subsequent recoverable syntax diagnostics in the same
        // compilation unit.  Lazy named subroutine bodies still need the
        // immediate failure that prevents delayed compilation from hiding it.
        String message = "Global symbol \"" + sigil + varName
                + "\" requires explicit package name (did you forget to declare \"my "
                + sigil + varName + "\"?)";
        if (!lazySubroutinesOnly) {
            ErrorMessageUtil.SourceLocation location = parser.ctx.errorUtil
                    .getSourceLocationAccurate(parser.tokenIndex);
            parser.deferDiagnostic(message + " at " + location.fileName()
                    + " line " + location.lineNumber() + ".\n");
            return;
        }
        throw PerlCompilerException.withSourceLocation(
                parser.tokenIndex, message, parser.ctx.errorUtil);
    }

    /**
     * Parses array and hash access operations within braces (for ${...} constructs).
     * This is similar to parseArrayHashAccess but stops at the closing brace.
     *
     * @param parser  the parser instance
     * @param operand the base variable node to which access operations are applied
     * @param isRegex whether this is in a regex context (affects bracket handling)
     * @return the modified operand with access operations applied
     */
    static Node parseArrayHashAccessInBraces(Parser parser, Node operand, boolean isRegex) {
        while (true) {
            // Skip whitespace, comments, etc. inside braces
            parser.tokenIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);

            if (parser.tokenIndex >= parser.tokens.size()) {
                break;
            }

            var token = parser.tokens.get(parser.tokenIndex);
            if (token.text.equals("}")) {
                // Hit the closing brace, stop parsing
                break;
            }

            var text = token.text;
            try {
                switch (text) {
                    case "[" -> {
                        if (isRegex) {
                            // In regex context, '[' might be a character class
                            // Need sophisticated lookahead to distinguish:
                            // $foo[$A] - array subscript (should interpolate)
                            // $foo[$A-Z] - character class (should NOT interpolate)
                            if (!isArraySubscriptInRegex(parser, parser.tokenIndex)) {
                                return operand; // Stop parsing, let caller handle as character class
                            }
                        }
                        operand = ParseInfix.parseInfixOperation(parser, operand, 0);
                        if (operand == null) {
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error: Missing closing bracket", parser.ctx.errorUtil);
                        }
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("str operand " + operand);
                    }
                    case "{" -> {
                        // Hash access
                        preprocessBackslashQuotesInInterpolatedHashAccess(parser, parser.tokenIndex);
                        operand = ParseInfix.parseInfixOperation(parser, operand, 0);
                        if (operand == null) {
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error: Missing closing brace", parser.ctx.errorUtil);
                        }
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("str operand " + operand);
                    }
                    case "->" -> {
                        // Method call or dereference
                        var previousIndex = parser.tokenIndex;
                        parser.tokenIndex++;
                        if (parser.tokenIndex < parser.tokens.size()) {
                            text = parser.tokens.get(parser.tokenIndex).text;
                            switch (text) {
                                case "[", "{", "@*", "$*", "%*", "&*", "$#", "@", "%" -> {
                                    // Dereference followed by access: $var->[0] or $var->{key}
                                    if (text.equals("{")) {
                                        preprocessBackslashQuotesInInterpolatedHashAccess(
                                                parser, parser.tokenIndex);
                                    }
                                    parser.tokenIndex = previousIndex;  // Re-parse "->"
                                    operand = ParseInfix.parseInfixOperation(parser, operand, 0);
                                    if (operand == null) {
                                        throw new PerlCompilerException(parser.tokenIndex, "syntax error: Unterminated dereference", parser.ctx.errorUtil);
                                    }
                                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("str operand " + operand);
                                }
                                default -> {
                                    // Not a dereference we can handle
                                    parser.tokenIndex = previousIndex;
                                    return operand; // Stop parsing
                                }
                            }
                        } else {
                            parser.tokenIndex = previousIndex;
                            return operand;
                        }
                    }
                    default -> {
                        // No more access operations we recognize
                        return operand;
                    }
                }
            } catch (PerlCompilerException e) {
                // Preserve the primary parser diagnostic (for example a
                // malformed regex within a subscript expression).  Wrapping
                // it here loses both its source ownership and useful near
                // excerpt.
                throw e;
            } catch (Exception e) {
                // If parsing fails, throw a more informative error
                throw new PerlCompilerException(parser.tokenIndex, "syntax error: Unterminated array or hash access", parser.ctx.errorUtil);
            }
        }
        return operand;
    }

    /**
     * Inside a double-quoted string, quotes delimiting an interpolated hash key
     * are escaped for the outer string: {@code "$ref->{\"key\"}"}.  The string
     * lexer preserves those backslashes, but the embedded expression parser must
     * see an ordinary quoted key.
     */
    private static void preprocessBackslashQuotesInInterpolatedHashAccess(
            Parser parser, int openingBraceIndex) {
        if (!parser.preprocessBracedBackslashQuotesInInterpolation) {
            return;
        }

        int scan = openingBraceIndex;
        int braceLevel = 0;
        while (scan < parser.tokens.size()) {
            String text = parser.tokens.get(scan).text;
            if ("{".equals(text)) {
                braceLevel++;
                scan++;
            } else if ("}".equals(text)) {
                braceLevel--;
                if (braceLevel == 0) {
                    return;
                }
                scan++;
            } else if ("\\".equals(text)
                    && scan + 1 < parser.tokens.size()
                    && "\"".equals(parser.tokens.get(scan + 1).text)) {
                parser.tokens.remove(scan);
            } else {
                scan++;
            }
        }
    }

    /**
     * Parses array and hash access operations following a variable.
     *
     * @param parser  the parser instance
     * @param operand the base variable node to which access operations are applied
     * @param isRegex whether this is in a regex context (affects bracket handling)
     * @return the modified operand with access operations applied
     */
    static Node parseArrayHashAccess(Parser parser, Node operand, boolean isRegex) {
        outerLoop:
        while (true) {
            if (parser.tokenIndex >= parser.tokens.size()) {
                break;
            }

            var token = parser.tokens.get(parser.tokenIndex);
            if (token.type == LexerTokenType.EOF) {
                break;
            }

            var text = token.text;
            try {
                switch (text) {
                    case "[" -> {
                        if (isRegex) {
                            // In regex context, '[' might be a character class
                            // Critical distinction:
                            // 1. Scalar variables: $foo[$A-Z] -> character class (should NOT interpolate)
                            // 2. Array variables: $X[-1] -> array element (should interpolate)

                            // Enhanced parsing logic that considers strict mode context
                            // Key insight: Strict mode affects how $foo[...] is parsed
                            //
                            // In NON-STRICT mode (like t/base/lex.t):
                            //   - $foo[$A-Z] works as character class (barewords allowed)
                            //   - $X[-1] works as array element access
                            //
                            // In STRICT mode:
                            //   - $foo[$A-Z] may cause parsing issues (barewords not allowed)
                            //   - Need more careful disambiguation

                            boolean shouldTreatAsCharacterClass = false;

                            if (operand instanceof OperatorNode opNode && "$".equals(opNode.operator)) {
                                // This is a scalar variable access like $foo or $X
                                // Use enhanced logic to distinguish array subscripts from character classes
                                if (!isArraySubscriptInRegex(parser, parser.tokenIndex)) {
                                    shouldTreatAsCharacterClass = true;
                                }
                            }

                            if (shouldTreatAsCharacterClass) {
                                // This is a character class pattern
                                break outerLoop; // Stop parsing, let caller handle as character class
                            }
                        }

                        // Check for malformed array access (unclosed bracket)
                        int savedIndex = parser.tokenIndex;
                        Node result = null;
                        try {
                            result = ParseInfix.parseInfixOperation(parser, operand, 0);
                        } catch (PerlCompilerException e) {
                            throw e;
                        } catch (Exception e) {
                            parser.tokenIndex = savedIndex;
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error: Unterminated array access", parser.ctx.errorUtil);
                        }

                        if (result == null) {
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error: Missing closing bracket", parser.ctx.errorUtil);
                        }
                        operand = result;
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("str operand " + operand);
                    }
                    case "{" -> {
                        // Hash access
                        preprocessBackslashQuotesInInterpolatedHashAccess(parser, parser.tokenIndex);
                        int savedIndex = parser.tokenIndex;
                        Node result = null;
                        try {
                            result = ParseInfix.parseInfixOperation(parser, operand, 0);
                        } catch (Exception e) {
                            parser.tokenIndex = savedIndex;
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error: Unterminated hash access", parser.ctx.errorUtil);
                        }

                        if (result == null) {
                            throw new PerlCompilerException(parser.tokenIndex, "syntax error: Missing closing brace", parser.ctx.errorUtil);
                        }
                        operand = result;
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("str operand " + operand);
                    }
                    case "->" -> {
                        // Method call or dereference
                        var previousIndex = parser.tokenIndex;
                        parser.tokenIndex++;
                        if (parser.tokenIndex < parser.tokens.size()) {
                            text = parser.tokens.get(parser.tokenIndex).text;
                            switch (text) {
                                case "[", "{", "@*", "$*", "%*", "&*", "$#", "@", "%" -> {
                                    // Dereference followed by access: $var->[0] or $var->{key}
                                    if (text.equals("{")) {
                                        preprocessBackslashQuotesInInterpolatedHashAccess(
                                                parser, parser.tokenIndex);
                                    }
                                    parser.tokenIndex = previousIndex;  // Re-parse "->"
                                    Node result = ParseInfix.parseInfixOperation(parser, operand, 0);
                                    if (result == null) {
                                        throw new PerlCompilerException(parser.tokenIndex, "syntax error: Unterminated dereference", parser.ctx.errorUtil);
                                    }
                                    operand = result;
                                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("str operand " + operand);
                                }
                                default -> {
                                    // Not a dereference we can handle
                                    parser.tokenIndex = previousIndex;
                                    break outerLoop;
                                }
                            }
                        } else {
                            parser.tokenIndex = previousIndex;
                            break outerLoop;
                        }
                    }
                    default -> {
                        // No more access operations
                        break outerLoop;
                    }
                }
            } catch (PerlCompilerException e) {
                // Re-throw PerlCompilerExceptions as-is
                throw e;
            } catch (Exception e) {
                // Convert other exceptions to PerlCompilerException
                throw new PerlCompilerException(parser.tokenIndex, "syntax error: " + e.getMessage(), parser.ctx.errorUtil);
            }
        }
        return operand;
    }

    /**
     * Parses a code reference variable, handling Perl's `&` code reference parsing rules.
     * This method is responsible for parsing expressions that start with `&`, which in Perl
     * can be used to refer to subroutines or to call them.
     *
     * @param parser the parser instance
     * @param token  The lexer token representing the `&` operator.
     * @return A Node representing the parsed code reference or subroutine call.
     */
    static Node parseCoderefVariable(Parser parser, LexerToken token) {
        int index = parser.tokenIndex;

        // Special case: detect &{sub ...} and parse as code block
        LexerToken nextToken = TokenUtils.peek(parser);
        if (nextToken.text.equals("{")) {
            // Look ahead to see if there's 'sub' after the brace (skipping whitespace)
            int lookAheadIndex = parser.tokenIndex + 1;
            while (lookAheadIndex < parser.tokens.size()) {
                LexerToken afterBrace = parser.tokens.get(lookAheadIndex);
                if (afterBrace.type == LexerTokenType.WHITESPACE) {
                    lookAheadIndex++;
                    continue;
                }
                if (afterBrace.type == LexerTokenType.IDENTIFIER && afterBrace.text.equals("sub")) {
                    // This is &{sub ...} - parse as code block
                    TokenUtils.consume(parser); // consume '{'
                    Node block = ParseBlock.parseBlock(parser);
                    TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                    OperatorNode codeRef = new OperatorNode("&", block, index);
                    // \&{sub ...} takes a coderef, but bare &{sub ...} is an
                    // invocation that shares the current @_ just like &name.
                    if (parser.parsingTakeReference) {
                        return codeRef;
                    }
                    BinaryOperatorNode callNode = new BinaryOperatorNode(
                            "(", block, atUnderscore(parser), index);
                    callNode.setAnnotation("shareCallerArgs", true);
                    return callNode;
                }
                break; // Not whitespace and not 'sub', so exit
            }
        }

        // Perl also permits a dynamic CORE coderef spelling such as
        // &CORE::$op(...).  The lexer presents this as CORE, ::, $, name;
        // parse it as a symbolic coderef whose name is "CORE::" plus the
        // runtime scalar value.
        int coreNameIndex = parser.tokenIndex;
        int coreSeparatorIndex = Whitespace.skipWhitespace(parser, coreNameIndex + 1, parser.tokens);
        int coreScalarIndex = coreSeparatorIndex < parser.tokens.size()
                ? Whitespace.skipWhitespace(parser, coreSeparatorIndex + 1, parser.tokens)
                : parser.tokens.size();
        if (nextToken.type == LexerTokenType.IDENTIFIER
                && nextToken.text.equals("CORE")
                && coreSeparatorIndex < parser.tokens.size()
                && parser.tokens.get(coreSeparatorIndex).text.equals("::")
                && coreScalarIndex < parser.tokens.size()
                && parser.tokens.get(coreScalarIndex).text.equals("$")) {
            parser.tokenIndex = coreNameIndex;
            TokenUtils.consume(parser); // CORE
            TokenUtils.peek(parser);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "::");
            TokenUtils.peek(parser);
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "$");
            Node dynamicName = parseVariable(parser, "$");
            Node qualifiedName = new BinaryOperatorNode(".",
                    new StringNode("CORE::", index), dynamicName, index);
            BlockNode codeRef = new BlockNode(List.of(qualifiedName), index);
            Node list;
            boolean shareArgs = false;
            if (!TokenUtils.peek(parser).text.equals("(")) {
                list = atUnderscore(parser);
                shareArgs = true;
            } else {
                list = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
            }
            BinaryOperatorNode callNode = new BinaryOperatorNode("(", codeRef, list, index);
            if (shareArgs) callNode.setAnnotation("shareCallerArgs", true);
            return callNode;
        }

        // IMPORTANT: Check for lexical subs BEFORE parsing as a variable
        // This handles &foo where foo is "our sub foo" or "my sub foo"
        LexerToken peeked = TokenUtils.peek(parser);
        if (peeked.type == LexerTokenType.IDENTIFIER) {
            String subName = peeked.text;
            String lexicalKey = "&" + subName;
            SymbolTable.SymbolEntry lexicalEntry = parser.ctx.symbolTable.getSymbolEntry(lexicalKey);

            if (lexicalEntry != null && lexicalEntry.ast() instanceof OperatorNode varNode) {
                // Check if this is an "our sub" - if so, replace with fully qualified name
                Boolean isOurSub = (Boolean) varNode.getAnnotation("isOurSub");
                if (isOurSub != null && isOurSub) {
                    String storedFullName = (String) varNode.getAnnotation("fullSubName");
                    if (storedFullName != null) {
                        // Consume the identifier token
                        TokenUtils.consume(parser);
                        // Create node with fully qualified name
                        Node qualifiedNode = new OperatorNode("&",
                                new IdentifierNode(storedFullName, index), index);

                        // Handle arguments if present
                        Node list;
                        boolean shareArgs = false;
                        if (!TokenUtils.peek(parser).text.equals("(")) {
                            list = atUnderscore(parser);
                            shareArgs = true; // &func shares caller's @_
                        } else {
                            list = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
                        }
                        BinaryOperatorNode callNode = new BinaryOperatorNode("(", qualifiedNode, list, index);
                        if (shareArgs) callNode.setAnnotation("shareCallerArgs", true);
                        return callNode;
                    }
                }

                // Check if this is a "my sub" or "state sub" - use hidden variable
                String hiddenVarName = (String) varNode.getAnnotation("hiddenVarName");
                if (hiddenVarName != null) {
                    if (parser.parsingTakeReference
                            && parser.ctx.symbolTable
                                    .isImportedLexicalSubroutineBinding(lexicalKey)
                            && WarningFlags.ckWarnForScope(parser.ctx.symbolTable, "closure")) {
                        WarnDie.warn(new RuntimeScalar("Subroutine \"&" + subName
                                        + "\" is not available"),
                                new RuntimeScalar(parser.ctx.errorUtil.warningLocation(index)));
                    }
                    if (parser.parsingFormatArgumentLine) {
                        parser.formatArgumentLexicalSubName = subName;
                    }
                    boolean runtimeLexicalSub = varNode.getBooleanAnnotation("runtimeLexicalSub");
                    String declaringPackage = (String) varNode.getAnnotation("declaringPackage");
                    String storageName = hiddenVarName;
                    if (!runtimeLexicalSub && declaringPackage != null && !hiddenVarName.contains("::")) {
                        storageName = declaringPackage + "::" + hiddenVarName;
                    }
                    // Consume the identifier token
                    TokenUtils.consume(parser);

                    // Create reference to hidden variable: &$hiddenVar
                    // IMPORTANT: For state variables, we need to preserve the ID from the declaration!
                    OperatorNode dollarOp = new OperatorNode("$",
                            new IdentifierNode(storageName, index), index);
                    // Propagate hiddenVarName annotation so that emitters can detect lexical subs
                    // (e.g., for `undef &x` and `defined(&x)` special handling)
                    dollarOp.setAnnotation("hiddenVarName", hiddenVarName);

                    // Copy the ID from the original declaration if it's a state variable
                    if (varNode.operator.equals("state") && varNode.operand instanceof OperatorNode innerNode) {
                        dollarOp.id = innerNode.id;
                    }

                    // If we're taking a reference (\&foo), return &$hiddenVar
                    // This becomes \&$hiddenVar which calls createCodeReference
                    // createCodeReference will detect the CODE value and return it directly
                    // But if the next token is '(', this is a call, not a reference take
                    if (parser.parsingTakeReference
                            && (!nextCodeRefTokenIsCall(parser)
                                || parser.parsingForLoopVariable)) {
                        return new OperatorNode("&", dollarOp, index);
                    }

                    // Handle arguments for actual calls (&foo or &foo())
                    // Use $hiddenVar directly - the () operator will handle dereferencing
                    Node list;
                    boolean shareArgs = false;
                    if (!TokenUtils.peek(parser).text.equals("(")) {
                        list = atUnderscore(parser);
                        shareArgs = true; // &func shares caller's @_
                    } else {
                        list = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
                    }
                    BinaryOperatorNode callNode = new BinaryOperatorNode("(", dollarOp, list, index);
                    if (shareArgs) callNode.setAnnotation("shareCallerArgs", true);
                    return callNode;
                }
            }
        }

        // Set a flag to allow parentheses after a variable, as in &$sub(...)
        boolean wasParsingForLoopVariable = parser.parsingForLoopVariable;
        parser.parsingForLoopVariable = true;
        // Parse the variable following the `&` sigil
        Node node = parseVariable(parser, token.text);
        // Reset the flag after parsing
        parser.parsingForLoopVariable = wasParsingForLoopVariable;
        annotateParseTimeCodeRef(parser, node);

        // CORE's compile-time pseudo-functions are valid through ampersand
        // syntax too (for example, &CORE::__FILE__).  parseVariable has
        // already consumed the qualified name, so normalize these references
        // directly to the corresponding core operator node.
        if (node instanceof OperatorNode coreRef
                && coreRef.operator.equals("&")
                && coreRef.operand instanceof IdentifierNode identifier
                && identifier.name.startsWith("CORE::")) {
            String coreName = identifier.name.substring("CORE::".length());
            if (coreName.equals("__FILE__") || coreName.equals("__LINE__")
                    || coreName.equals("__PACKAGE__") || coreName.equals("__SUB__")) {
                // An ampersand call still honours the empty prototype of the
                // CORE pseudo-functions.  Previously this branch returned a
                // compile-time value before consuming `(...)`, leaving its
                // arguments to be parsed as a separate expression.
                if (peek(parser).text.equals("(")) {
                    TokenUtils.consume(parser);
                    if (!peek(parser).text.equals(")")) {
                        parser.throwError("Too many arguments for " + coreName);
                    }
                    TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
                }
                var location = parser.ctx.errorUtil.getSourceLocationAccurate(index);
                return switch (coreName) {
                    case "__FILE__" -> new StringNode(location.fileName(), index);
                    case "__LINE__" -> new NumberNode(Integer.toString(location.lineNumber()), index);
                    case "__PACKAGE__" -> new StringNode(
                            parser.ctx.symbolTable.getCurrentPackage(), index);
                    default -> new OperatorNode(coreName, new ListNode(index), index);
                };
            }
        }

        // If we are parsing a reference (e.g., \&sub or defined(&sub)),
        // return the node without adding parameters.
        // But if the next token is '(', this is a call like defined(&$sub("args")),
        // so we should parse the arguments and treat it as a call.
        if (parser.parsingTakeReference
                && (!nextCodeRefTokenIsCall(parser) || parser.parsingForLoopVariable)) {
            return node;
        }

        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parse & node: " + node);

        // Check if the node is an OperatorNode with a BinaryOperatorNode operand
        if (node instanceof OperatorNode operatorNode) {
            if (operatorNode.operand instanceof IdentifierNode identifierNode
                    && identifierNode.name.equals("CORE::__SUB__")
                    && parser.ctx.symbolTable.isFeatureCategoryEnabled("current_sub")) {
                // &CORE::__SUB__
                return new OperatorNode("__SUB__", new ListNode(index), index);
            }

            if (operatorNode.operand instanceof BinaryOperatorNode binaryOperatorNode) {
                // If the operator is `(`, return the BinaryOperatorNode directly
                if (binaryOperatorNode.operator.equals("(")) {
                    return binaryOperatorNode;
                }
            }
        }

        // An explicit &name invocation, like an ordinary named call, resolves
        // the current CODE slot at the call site. Lazy routines commonly
        // replace themselves through eval and then invoke &name to enter the
        // replacement. Snapshotting the old CV instead recurses into the
        // lazy wrapper.
        if (node instanceof OperatorNode operatorNode
                && operatorNode.operator.equals("&")
                && operatorNode.operand instanceof IdentifierNode) {
            operatorNode.setAnnotation("directNamedCall", true);
            operatorNode.setAnnotation("retainTargetIfDeletedBeforeCallsiteInstall", true);
            Object parseTimeRef = operatorNode.getAnnotation("parseTimeCodeRef");
            if (parseTimeRef instanceof RuntimeScalar codeRef
                    && codeRef.type == RuntimeScalarType.CODE
                    && codeRef.value instanceof RuntimeCode) {
                // This call may live in a lazily compiled subroutine. Keep its
                // parse-time CV alive in an independent scalar until RuntimeCode
                // installs the callsite owner. The visible glob slot itself can
                // be emptied by deletion before lazy compilation happens.
                operatorNode.setAnnotation("deferredDirectCallTarget",
                        GlobalVariable.snapshotDeferredDirectCallTarget(codeRef));
            }
        }

        Node list;
        boolean shareArgs = false;
        // If the next token is not `(`, handle auto-call by transforming `&subr` to `&subr(@_)`
        if (!peek(parser).text.equals("(")) {
            list = atUnderscore(parser);
            shareArgs = true; // &func shares caller's @_
        } else {
            // Otherwise, parse the list of arguments
            list = ListParser.parseZeroOrMoreList(parser,
                    0,
                    false,
                    true,
                    false,
                    false);
        }

        // Handle cases where the node is an OperatorNode
        if (node instanceof OperatorNode operatorNode) {
            // If the operand is another OperatorNode, transform &$sub to $sub(@_)
            if (operatorNode.operand instanceof OperatorNode) {
                node = operatorNode.operand;
            } else if (operatorNode.operand instanceof BlockNode blockNode) {
                // If the operand is a BlockNode, transform &{$sub} to $sub(@_)
                node = blockNode;
            }
        }

        // Return a new BinaryOperatorNode representing the function call with arguments
        BinaryOperatorNode callNode = new BinaryOperatorNode("(", node, list, parser.tokenIndex);
        if (shareArgs) callNode.setAnnotation("shareCallerArgs", true);
        return callNode;
    }

    /**
     * Checks whether a code-reference term is immediately followed by call
     * parentheses without asking whitespace skipping to process a heredoc.
     * Crossing the header newline here can consume the next statement while
     * the surrounding expression is still being parsed.
     */
    private static boolean nextCodeRefTokenIsCall(Parser parser) {
        if (!parser.deferHeredocAfterCodeReference) {
            return peek(parser).text.equals("(");
        }
        int next = parser.tokenIndex;
        while (next < parser.tokens.size()
                && parser.tokens.get(next).type == LexerTokenType.WHITESPACE) {
            next++;
        }
        return next < parser.tokens.size()
                && parser.tokens.get(next).type == LexerTokenType.OPERATOR
                && parser.tokens.get(next).text.equals("(");
    }

    private static void annotateParseTimeCodeRef(Parser parser, Node node) {
        if (!(node instanceof OperatorNode operatorNode)
                || !operatorNode.operator.equals("&")
                || !(operatorNode.operand instanceof IdentifierNode identifierNode)) {
            return;
        }

        String fullName = NameNormalizer.normalizeVariableName(
                identifierNode.name,
                parser.ctx.symbolTable.getCurrentPackage());
        RuntimeScalar codeRef = null;
        if (GlobalVariable.isGlobalCodeRefDefined(fullName)) {
            codeRef = GlobalVariable.getGlobalCodeRef(fullName);
        } else {
            codeRef = GlobalVariable.createPseudoConstantCodeRef(fullName);
        }
        if (codeRef != null) {
            operatorNode.setAnnotation("parseTimeCodeRef", codeRef);
        }
    }

    /**
     * Parses a braced variable expression like {@code ${var}} or {@code ${expr}}.
     *
     * <p>This method handles various braced forms:
     * <ul>
     *   <li>Simple braced variables: {@code ${var}}, {@code @{array}}, {@code %{hash}}</li>
     *   <li>Complex expressions: {@code ${$ref}}, {@code ${expr}}</li>
     *   <li>Array/hash access: {@code ${array[0]}}, {@code ${hash{key}}}</li>
     *   <li>Empty braces: {@code ${}} (returns empty string)</li>
     * </ul>
     *
     * <p>The method is shared between regular variable parsing and string interpolation.
     * When used in string interpolation context, it handles special escaping rules for
     * quotes inside the braces (e.g., {@code "${\"quoted\"}"})</p>
     *
     * @param parser                the parser instance
     * @param sigil                 the sigil that precedes the braced expression ($, @, %, etc.)
     * @param isStringInterpolation true if parsing within a string interpolation context
     * @return A Node representing the parsed braced variable expression
     * @throws PerlCompilerException if the braced expression is malformed or unterminated
     */
    public static Node parseBracedVariable(Parser parser, String sigil, boolean isStringInterpolation) {
        return parseBracedVariable(parser, sigil, isStringInterpolation, null);
    }

    /**
     * Parses a braced variable, retaining the quote-like context when this is
     * an interpolation.  Perl's EOF diagnostic distinguishes an unfinished
     * {@code "@{"} from an ordinary unfinished braced expression.
     */
    public static Node parseBracedVariable(Parser parser, String sigil,
                                            boolean isStringInterpolation,
                                            String interpolationContext) {
        int bracedExpressionStart = parser.tokenIndex;
        int startLineNumber = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex - 1); // Save line number before peek() side effects
        TokenUtils.consume(parser); // Consume the '{'

        // `$#` and `$*` stopped being special variables in Perl 5.30.  The
        // unbraced forms are rejected by ParsePrimary/parseVariable, but the
        // braced spelling used to bypass that check.  In particular `${#}`
        // fell through into the generic braced-expression parser and could
        // run past EOF.  Keep the check here, before interpreting the brace
        // contents as either a symbolic variable name or an expression.
        if ("$".equals(sigil) && isRemovedPunctuationVariable(parser, "#")) {
            parser.throwCleanError("$# is no longer supported as of Perl 5.30");
        }
        if ("$".equals(sigil) && isRemovedPunctuationVariable(parser, "*")) {
            parser.throwCleanError("$* is no longer supported as of Perl 5.30");
        }

        // Files with malformed UTF-8 are represented byte-for-byte until a
        // parser context consumes them.  A raw non-ASCII byte cannot start a
        // name inside a braced aggregate dereference such as @{\xD7}; reject
        // it before the generic expression parser turns the byte into an
        // identifier or an unterminated-brace error.
        LexerToken firstBracedToken = TokenUtils.peek(parser);
        if ("@".equals(sigil)
                && parser.ctx.compilerOptions.sourceHasMalformedUtf8Bytes
                && !firstBracedToken.text.isEmpty()
                && firstBracedToken.text.codePointAt(0) > 0x7F) {
            int byteValue = firstBracedToken.text.codePointAt(0);
            parser.throwCleanError("Unrecognized character "
                    + String.format("\\x%02X", byteValue)
                    + "; marked by <-- HERE after " + sigil + "{<-- HERE near column 3");
        }

        // Check if this is an empty ${} construct
        if (TokenUtils.peek(parser).text.equals("}")) {
            TokenUtils.consume(parser); // Consume the '}'
            return new OperatorNode(sigil, new StringNode("", parser.tokenIndex), parser.tokenIndex);
        }

        // In `%{; EXPR}`, the semicolon disambiguates the braces as a
        // dereference operand rather than `%;{...}` (the punctuation hash
        // followed by a hash subscript). Parse the expression after the
        // separator directly, preserving the hashref value for assignment.
        if ("%".equals(sigil) && TokenUtils.peek(parser).text.equals(";")) {
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ";");
            Node expression = parser.parseExpression(0);
            if (!TokenUtils.peek(parser).text.equals("}")) {
                throw new PerlCompilerException(parser.tokenIndex,
                        "Missing closing brace in variable interpolation", parser.ctx.errorUtil);
            }
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
            return new OperatorNode(sigil, expression, parser.tokenIndex);
        }

        // *{EXPR}: either a glob NAME (`*{P2::ISA}`) or a full expression (`*{ qualify $_[0], ... }`).
        // Never parse a lone qualified identifier with ParseBlock — strict subs rejects it as a
        // useless statement (perl5_t/t/mro/basic.t). When `{` is not followed by a single
        // identifier up to `}`, fall back to ParseBlock like Perl's expression-in-braces form.
        if ("*".equals(sigil)) {
            int savedIdx = parser.tokenIndex;
            parser.tokenIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
            String globInnerName = IdentifierParser.parseComplexIdentifierInner(parser, true, true);
            if (globInnerName != null && !globInnerName.isEmpty()) {
                if (!isMaybeOperator(globInnerName, parser)
                        && !isBuiltinFunctionFollowedByArrow(globInnerName, parser)) {
                    parser.tokenIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
                    if (TokenUtils.peek(parser).text.equals("}")) {
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                        int idx = parser.tokenIndex;
                        return new OperatorNode(sigil, new IdentifierNode(globInnerName, idx), idx);
                    }
                }
            }
            parser.tokenIndex = savedIdx;

            boolean savedInsideBracedDereference = parser.insideBracedDereference;
            boolean savedParsingTakeReference = parser.parsingTakeReference;
            parser.parsingTakeReference = false;
            try {
                BlockNode block = ParseBlock.parseBlock(parser);
                if (!TokenUtils.peek(parser).text.equals("}")) {
                    throw new PerlCompilerException(
                            parser.tokenIndex,
                            "Missing closing brace in *{...} construct",
                            parser.ctx.errorUtil);
                }
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                return new OperatorNode(sigil, block, parser.tokenIndex);
            } finally {
                parser.insideBracedDereference = savedInsideBracedDereference;
                parser.parsingTakeReference = savedParsingTakeReference;
            }
        }

        // For qq-like interpolation, preprocess \" sequences IN PLACE (not qx/command strings).
        if (isStringInterpolation && parser.preprocessBracedBackslashQuotesInInterpolation) {
            int startIndex = parser.tokenIndex;
            int braceLevel = 1;

            while (braceLevel > 0 && parser.tokenIndex < parser.tokens.size()) {
                var token = parser.tokens.get(parser.tokenIndex);
                if (token.type == LexerTokenType.EOF) {
                    break;
                }

                if (token.text.equals("{")) {
                    braceLevel++;
                    parser.tokenIndex++;
                } else if (token.text.equals("}")) {
                    braceLevel--;
                    if (braceLevel == 0) {
                        break; // Don't consume the closing brace yet
                    }
                    parser.tokenIndex++;
                } else if (token.text.equals("\\") && parser.tokenIndex + 1 < parser.tokens.size()) {
                    var nextToken = parser.tokens.get(parser.tokenIndex + 1);
                    if (nextToken.text.equals("\"")) {
                        // Just remove the backslash - the quote token will slide down to current position
                        parser.tokens.remove(parser.tokenIndex);
                        // DON'T increment tokenIndex - the quote is now at the current position
                        // and we want to move past it in the next iteration
                    } else {
                        parser.tokenIndex++;
                    }
                } else {
                    parser.tokenIndex++;
                }
            }

            // Reset to start position and continue with original parsing logic
            parser.tokenIndex = startIndex;
        }

        // Continue with original parsing logic - this preserves context for special variables
        int savedIndex = parser.tokenIndex;

        // Check if this starts with ^ (control character variable)
        String bracedVarName = null;
        if (parser.tokens.get(parser.tokenIndex).text.equals("^")) {
            // Save position before trying to parse ^ variable
            int beforeCaret = parser.tokenIndex;
            parser.tokenIndex++; // consume ^

            // Now parse the identifier part after ^
            String identifier = IdentifierParser.parseComplexIdentifierInner(parser, false);
            if (identifier != null && !identifier.isEmpty()) {
                // Convert ^X to control character as parseComplexIdentifier would do
                char firstChar = identifier.charAt(0);
                String ctrlChar;
                if (firstChar >= 'A' && firstChar <= 'Z') {
                    ctrlChar = String.valueOf((char) (firstChar - 'A' + 1));
                } else if (firstChar >= 'a' && firstChar <= 'z') {
                    ctrlChar = String.valueOf((char) (firstChar - 'a' + 1));
                } else if (firstChar == '@') {
                    ctrlChar = String.valueOf((char) 0);
                } else if (firstChar >= '[' && firstChar <= '_') {
                    ctrlChar = String.valueOf((char) (firstChar - '[' + 27));
                } else if (firstChar == '?') {
                    ctrlChar = String.valueOf((char) 127);
                } else {
                    ctrlChar = String.valueOf(firstChar);
                }
                bracedVarName = ctrlChar + identifier.substring(1);
            } else {
                // Failed to parse identifier after ^, restore position
                parser.tokenIndex = beforeCaret;
            }
        }

        // If we didn't parse a ^ variable, try normal parsing
        if (bracedVarName == null) {
            bracedVarName = IdentifierParser.parseComplexIdentifierInner(parser, true);
        }

        if (bracedVarName != null) {
            // A simple braced numeric variable follows the same spelling
            // rules as its unbraced counterpart.  This validation normally
            // happens in parseVariable(), but ${00} takes this direct braced
            // path and used to bypass it entirely.
            IdentifierParser.validateIdentifier(parser, bracedVarName, savedIndex);

            // In a dereference such as `%{ $ {*$glob}{Keys} }` or `%{ @{$expr}[0] }`,
            // the inner sigil starts a nested expression when followed by a brace or
            // sub-expression, rather than naming a punctuation variable like `%@`.
            // Fall back to block parsing so the nested dereference remains intact.
            int nextAfterSigil = skipLiteralWhitespace(parser, parser.tokenIndex);
            String nextAfterSigilText = nextAfterSigil < parser.tokens.size()
                    ? parser.tokens.get(nextAfterSigil).text : "";
            boolean isNestedSigilDeref = ((sigil.equals("%") || sigil.equals("@") || sigil.equals("&"))
                    && bracedVarName.equals("$"))
                    || ((bracedVarName.equals("@") || bracedVarName.equals("%")
                            || bracedVarName.equals("&") || bracedVarName.equals("*"))
                        && !nextAfterSigilText.equals("}"));
            if (isNestedSigilDeref) {
                bracedVarName = null;
                parser.tokenIndex = savedIndex;
            }
        }

        if (bracedVarName != null) {
            // Check if this might be ambiguous with an operator
            boolean isAmbiguous = isAmbiguousOperatorName(bracedVarName);

            // Check if this is potentially an operator (s, m, q, etc.) followed by delimiter
            if (isMaybeOperator(bracedVarName, parser)) {
                // Reset and parse as expression
                parser.tokenIndex = savedIndex;
            } else if (isBuiltinFunctionFollowedByArrow(bracedVarName, parser)
                    || isFollowedByArrow(parser)) {
                // An identifier followed by -> is an expression, not a variable name.
                // Example: @{ shift->{'pagers'} } should be @{ (shift)->{'pagers'} }
                // and @{ CONSTANT->{list} } dereferences the constant's value.
                parser.tokenIndex = savedIndex;
            } else {
                Node operand = new OperatorNode(sigil, new IdentifierNode(bracedVarName, parser.tokenIndex), parser.tokenIndex);

                try {
                    int beforeAccess = parser.tokenIndex;
                    operand = parseArrayHashAccessInBraces(parser, operand, isStringInterpolation);

                    // Check if we successfully parsed to the closing brace
                    if (TokenUtils.peek(parser).text.equals("}")) {
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

                        // Issue ambiguity warning if needed (not inside string interpolation,
                        // matching Perl 5 which only warns in code context)
                        if (isAmbiguous && !isStringInterpolation) {
                            String accessType = "";
                            if (operand instanceof BinaryOperatorNode binOp) {
                                if (binOp.operator.equals("[")) {
                                    accessType = "[...]";
                                } else if (binOp.operator.equals("{")) {
                                    accessType = "{...}";
                                }
                            }

                            if (accessType.isEmpty()) {
                                // Simple variable like ${s}
                                WarnDie.warn(
                                        new RuntimeScalar("Ambiguous use of ${" + bracedVarName + "} resolved to $" + bracedVarName),
                                        new RuntimeScalar(parser.ctx.errorUtil.errorMessage(parser.tokenIndex, "")),
                                        null, 0
                                );
                            } else {
                                // Array/hash access like ${tr[10]}
                                WarnDie.warn(
                                        new RuntimeScalar("Ambiguous use of ${" + bracedVarName + accessType + "} resolved to $" + bracedVarName + accessType),
                                        new RuntimeScalar(parser.ctx.errorUtil.errorMessage(parser.tokenIndex, "")),
                                        null, 0
                                );
                            }
                        }

                        String next = operand instanceof BinaryOperatorNode access
                                ? access.operator : followingVariableToken(parser);
                        materializeImplicitPackageAggregate(parser, sigil, bracedVarName, next);
                        return operand;
                    } else {
                        // We didn't reach the closing brace, which means there's more content
                        // that couldn't be parsed as array/hash access. This might be an operator.
                        parser.tokenIndex = savedIndex;
                    }
                } catch (Exception e) {
                    if (e instanceof PerlParserException) {
                        throw (PerlParserException) e;
                    }
                    parser.tokenIndex = savedIndex;
                }
            }
        } else {
            parser.tokenIndex = savedIndex;
        }

        // Check for heredoc constructs like ${<<END} which should evaluate to empty string
        // The challenge is distinguishing ${<<END} from ${<...>} where $< is a special variable
        if (parser.tokenIndex < parser.tokens.size()) {
            int heredocTokenIndex = parser.tokenIndex;
            var currentToken = parser.tokens.get(parser.tokenIndex);
            if (currentToken.text.equals("<")) {
                // Look ahead for <<IDENTIFIER. The lexer keeps the two angle
                // brackets as separate tokens in this braced interpolation.
                int identifierIndex = parser.tokenIndex + 1;
                if (identifierIndex < parser.tokens.size()
                        && parser.tokens.get(identifierIndex).text.equals("<")) {
                    identifierIndex++;
                }
                if (identifierIndex < parser.tokens.size()) {
                    var nextToken = parser.tokens.get(identifierIndex);
                    if (nextToken.type == LexerTokenType.IDENTIFIER) {
                        // This looks like <<IDENTIFIER - treat as heredoc in ${<<END} context

                        // A braced interpolation may queue multiple heredocs,
                        // separated by semicolons: ${<<EOY; <<EOZ}.  Consume
                        // the whole declaration list before the closing brace;
                        // the bodies are processed later by the parent parser.
                        String firstIdentifier = null;
                        List<Node> heredocExpressions = new ArrayList<>();
                        while (true) {
                            String identifier = nextToken.text;
                            if (firstIdentifier == null) firstIdentifier = identifier;
                            parser.tokenIndex = identifierIndex + 1;

                            OperatorNode heredocNode = new OperatorNode("HEREDOC", null, parser.tokenIndex);
                            heredocNode.setAnnotation("identifier", identifier);
                            heredocNode.setAnnotation("delimiter", "\"");
                            parser.getHeredocNodes().add(heredocNode);
                            heredocExpressions.add(heredocNode);

                            if (TokenUtils.peek(parser).text.equals("}")) {
                                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                                break;
                            }
                            if (!TokenUtils.peek(parser).text.equals(";")) {
                                String message = "Can't find string terminator \"" + firstIdentifier
                                        + "\" anywhere before EOF";
                                if (parser.baseLineNumber > 0 && parser.baseSourceFileName != null) {
                                    throw new PerlCompilerException(message + " at " + parser.baseSourceFileName
                                            + " line " + parser.sourceLineAt(heredocTokenIndex) + ".\n");
                                }
                                throw PerlCompilerException.withSourceLocation(
                                        heredocTokenIndex, message, parser.ctx.errorUtil);
                            }
                            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ";");
                            while (parser.tokenIndex < parser.tokens.size()
                                    && parser.tokens.get(parser.tokenIndex).type == LexerTokenType.WHITESPACE) {
                                parser.tokenIndex++;
                            }
                            if (!TokenUtils.peek(parser).text.equals("<")
                                    && !TokenUtils.peek(parser).text.equals("<<")) {
                                throw PerlCompilerException.withSourceLocation(
                                        heredocTokenIndex, "Missing heredoc after ';'", parser.ctx.errorUtil);
                            }
                            if (TokenUtils.peek(parser).text.equals("<<")) {
                                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "<<");
                            } else {
                                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "<");
                                if (!TokenUtils.peek(parser).text.equals("<")) {
                                    throw PerlCompilerException.withSourceLocation(
                                            heredocTokenIndex, "Missing heredoc after ';'", parser.ctx.errorUtil);
                                }
                                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "<");
                            }
                            identifierIndex = parser.tokenIndex;
                            if (identifierIndex >= parser.tokens.size()
                                    || parser.tokens.get(identifierIndex).type != LexerTokenType.IDENTIFIER) {
                                throw PerlCompilerException.withSourceLocation(
                                        heredocTokenIndex, "Missing heredoc identifier", parser.ctx.errorUtil);
                            }
                            nextToken = parser.tokens.get(identifierIndex);
                        }

                        // Keep the queued heredocs in the expression so their
                        // interpolated bodies execute when the parent string
                        // is evaluated.  A single heredoc retains the ordinary
                        // scalar shape; multiple declarations form a list.
                        if (heredocExpressions.size() == 1) {
                            return new OperatorNode(sigil, heredocExpressions.getFirst(), parser.tokenIndex);
                        }
                        return new ListNode(heredocExpressions, parser.tokenIndex);
                    }
                }
            }
        }

// Fall back to parsing as a block.
        // Inside a braced aggregate dereference, a nested {} starts an
        // expression in term context. For example, @{ { reverse %hash } }
        // uses the inner braces as a hash reference, not a statement block.
        boolean savedInsideBracedDereference = parser.insideBracedDereference;
        // Reset parsingTakeReference inside block context: the block inside @{...} is an
        // independent evaluation context, so \@{&func} should call &func (not take a reference).
        boolean savedParsingTakeReference = parser.parsingTakeReference;
        if (sigil.equals("%") || sigil.equals("@")) {
            parser.insideBracedDereference = true;
        }
        parser.parsingTakeReference = false;
        try {
            BlockNode block = ParseBlock.parseBlock(parser);
            if (!TokenUtils.peek(parser).text.equals("}")) {
                throw new PerlCompilerException(parser.tokenIndex, "Missing closing brace in variable interpolation", parser.ctx.errorUtil);
            }
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
            if (block.elements.size() == 1 && block.elements.getFirst() instanceof OperatorNode operatorNode && operatorNode.operator.equals("*")) {
                // ${*F} is a fancy way to say $Package::F (glob dereference of bareword)
                // But ${*{expr}} or @{*{expr}} should remain as glob dereference of expression
                // This distinction is critical for Moo's extends which uses:
                //   @{*{_getglob("${target}::ISA")}} = @_
                // Without this check, *{expr} would be incorrectly unwrapped like *F
                if (operatorNode.operand instanceof IdentifierNode identifierNode) {
                    identifierNode.name = NameNormalizer.normalizeVariableName(identifierNode.name, parser.ctx.symbolTable.getCurrentPackage());
                    OperatorNode dereference = new OperatorNode(sigil, operatorNode.operand, parser.tokenIndex);
                    if (sigil.equals("*")) {
                        dereference.setAnnotation("explicitGlobDereference", true);
                    }
                    return dereference;
                }
                // When operand is NOT an IdentifierNode (e.g., it's a block like {expr}),
                // fall through to return the full block as the dereference target
            }
            return new OperatorNode(sigil, block, parser.tokenIndex);
        } catch (PerlCompilerException e) {
            // An actual omitted closing brace is normalized below for Perl's
            // traditional diagnostic.  Do not hide a concrete syntax error
            // raised while parsing the braced expression itself: doing so
            // turns malformed code such as @{if(0){sub d{]]] into a misleading
            // EOF-only "Missing right curly" error.
            if (!e.getMessage().startsWith("Missing closing brace in variable interpolation")) {
                // ErrorMessageUtil deliberately omits a leading "{" from its
                // generic context window.  Here that brace is the malformed
                // braced-interpolation expression itself, immediately followed
                // by `]`, so preserve the compact Perl diagnostic context.
                if (hasMalformedBracedInterpolation(parser, bracedExpressionStart)) {
                    var location = parser.ctx.errorUtil
                            .getSourceLocationAccurate(bracedExpressionStart);
                    throw new PerlCompilerException("syntax error at "
                            + location.fileName() + " line " + location.lineNumber()
                            + ", near \"{]\"\n");
                }
                throw e;
            }
            // Fall through to the historical unterminated-brace diagnostic.
            String fileName = parser.ctx.errorUtil.getFileName();
            String location = interpolationContext == null
                    ? "at end of line" : "within " + interpolationContext;
            String multiLineError = "Missing right curly or square bracket at " + fileName + " line " + startLineNumber + ", " + location + "\n" +
                    "syntax error at " + fileName + " line " + startLineNumber + ", at EOF\n" +
                    "Execution of " + fileName + " aborted due to compilation errors.\n";
            throw new PerlParserException(multiLineError);
        } catch (Exception e) {
            // Use the saved line number from before peek() side effects
            String fileName = parser.ctx.errorUtil.getFileName();
            String location = interpolationContext == null
                    ? "at end of line" : "within " + interpolationContext;
            String multiLineError = "Missing right curly or square bracket at " + fileName + " line " + startLineNumber + ", " + location + "\n" +
                    "syntax error at " + fileName + " line " + startLineNumber + ", at EOF\n" +
                    "Execution of " + fileName + " aborted due to compilation errors.\n";
            throw new PerlParserException(multiLineError);
        } finally {
            parser.insideBracedDereference = savedInsideBracedDereference;
            parser.parsingTakeReference = savedParsingTakeReference;
        }
    }

    /**
     * True when the just-opened braced scalar contains one of the removed
     * punctuation variables, either directly (`${#}`) or as its symbolic
     * quoted name (`${"#"}`).  Do not match a general expression: these
     * spellings are deliberately restricted to a single punctuation token.
     */
    private static boolean isRemovedPunctuationVariable(Parser parser, String punctuation) {
        // Do not use Whitespace.skipWhitespace here: it treats `#` as the
        // beginning of a source comment, which is exactly the punctuation we
        // need to recognize in `${#}`.
        int index = skipLiteralWhitespace(parser, parser.tokenIndex);
        if (index >= parser.tokens.size()) {
            return false;
        }
        if (punctuation.equals(parser.tokens.get(index).text)) {
            index = skipLiteralWhitespace(parser, index + 1);
            return index < parser.tokens.size() && "}".equals(parser.tokens.get(index).text);
        }

        String quote = parser.tokens.get(index).text;
        if (!"'".equals(quote) && !"\"".equals(quote)) {
            return false;
        }
        int valueIndex = index + 1;
        if (valueIndex >= parser.tokens.size() || !punctuation.equals(parser.tokens.get(valueIndex).text)) {
            return false;
        }
        int closeQuoteIndex = valueIndex + 1;
        if (closeQuoteIndex >= parser.tokens.size() || !quote.equals(parser.tokens.get(closeQuoteIndex).text)) {
            return false;
        }
        int closeBraceIndex = skipLiteralWhitespace(parser, closeQuoteIndex + 1);
        return closeBraceIndex < parser.tokens.size() && "}".equals(parser.tokens.get(closeBraceIndex).text);
    }

    private static int skipLiteralWhitespace(Parser parser, int index) {
        while (index < parser.tokens.size()) {
            LexerTokenType type = parser.tokens.get(index).type;
            if (type != LexerTokenType.WHITESPACE && type != LexerTokenType.NEWLINE) {
                break;
            }
            index++;
        }
        return index;
    }

    private static boolean hasMalformedBracedInterpolation(Parser parser, int start) {
        for (int i = start + 1; i + 1 < parser.tokens.size(); i++) {
            if (parser.tokens.get(i).type == LexerTokenType.EOF) {
                return false;
            }
            if ("{".equals(parser.tokens.get(i).text)
                    && parser.tokens.get(i + 1).text.startsWith("]")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if the given identifier might be the start of an operator rather than a variable name.
     * This handles cases like ${s|||} where 's' could be either a variable or the substitution operator.
     */
    private static boolean isMaybeOperator(String identifier, Parser parser) {
        // Check if this could be a quote-like operator
        if (isAmbiguousOperatorName(identifier)) {
            // Look at what follows
            if (parser.tokenIndex < parser.tokens.size()) {
                var nextToken = parser.tokens.get(parser.tokenIndex);
                // If followed by a delimiter character (not alphanumeric, _, [, {, or }), it's likely an operator
                if (nextToken.text.length() == 1) {
                    char ch = nextToken.text.charAt(0);
                    // Exclude [ and { because those indicate array/hash access on a variable
                    return !Character.isLetterOrDigit(ch) && ch != '_' && ch != '}' && ch != '[' && ch != '{';
                }
            }
        }
        return false;
    }

    /**
     * Checks if an identifier name could be ambiguous with a Perl operator.
     */
    private static boolean isAmbiguousOperatorName(String identifier) {
        return "s".equals(identifier) || "m".equals(identifier) || "q".equals(identifier) ||
                "qx".equals(identifier) || "qr".equals(identifier) || "y".equals(identifier) ||
                "tr".equals(identifier) || "qq".equals(identifier) || "qw".equals(identifier);
    }

    /**
     * Checks if the identifier is a built-in function that returns a value and is followed by '->'.
     * In contexts like @{ shift->{'key'} }, 'shift' should be parsed as a function call, not as @shift.
     * <p>
     * Example:
     * - @{ shift->{'pagers'} } should be @{ (shift)->{'pagers'} }, not @shift->{'pagers'}
     * - %{ caller(1)->[3] } should be %{ (caller(1))->[3] }, not %caller(1)->[3]
     */
    /** True when the next non-whitespace token is {@code ->}, so the identifier just read starts an expression. */
    private static boolean isFollowedByArrow(Parser parser) {
        int nextIdx = skipLiteralWhitespace(parser, parser.tokenIndex);
        return nextIdx < parser.tokens.size()
                && "->".equals(parser.tokens.get(nextIdx).text);
    }

    private static boolean isBuiltinFunctionFollowedByArrow(String identifier, Parser parser) {
        // List of built-in functions that commonly return objects/references
        // and might be used with -> for method calls or dereferences
        switch (identifier) {
            case "shift", "pop", "caller", "bless", "ref", "tied", "prototype",
                 "localtime", "gmtime", "stat", "lstat", "each", "keys", "values" -> {
                // Check if followed by ->
                int nextIdx = skipLiteralWhitespace(parser, parser.tokenIndex);
                if (nextIdx < parser.tokens.size()) {
                    var nextToken = parser.tokens.get(nextIdx);
                    return "->".equals(nextToken.text);
                }
            }
        }
        return false;
    }

    /**
     * Determines if a '[' in regex context should be treated as an array subscript
     * rather than a character class by looking ahead for character class patterns.
     *
     * <p>This is a critical disambiguation in regex string interpolation. Consider:
     * <pre>
     * /$foo[$A]/    # Array subscript - interpolate $foo[$A]
     * /$foo[$A-Z]/  # Character class - do NOT interpolate, treat as literal
     * /$foo[0]/     # Array subscript - interpolate $foo[0]
     * /$foo[a-z]/   # Character class - do NOT interpolate
     * </pre>
     *
     * <p>The method uses lookahead to detect the pattern:
     * <ul>
     *   <li>Array subscript: {@code [expr]} where expr is a simple variable or number</li>
     *   <li>Character class: {@code [x-y]} where there's a dash indicating a range</li>
     * </ul>
     *
     * @param parser       the parser instance
     * @param bracketIndex the index of the '[' token
     * @return true if this should be treated as array subscript, false for character class
     */
    private static boolean isArraySubscriptInRegex(Parser parser, int bracketIndex) {
        // Look ahead to distinguish between:
        // $foo[$A] - array subscript (should interpolate)
        // $foo[$A-Z] - character class (should NOT interpolate)
        // $foo[0] - array subscript with number (should interpolate)
        // $foo[a-z] - character class (should NOT interpolate)

        int index = bracketIndex + 1; // Skip the '['
        // An opening bracket with no closing bracket in this quote-like source
        // is an unfinished interpolation subscript, not a regex character
        // class.  Let the interpolation parser issue Perl's structural EOF
        // diagnostic before the regex backend sees the malformed class.
        boolean hasClosingBracket = false;
        for (int scan = index; scan < parser.tokens.size(); scan++) {
            if ("]".equals(parser.tokens.get(scan).text)) {
                hasClosingBracket = true;
                break;
            }
            if (parser.tokens.get(scan).type == LexerTokenType.EOF) break;
        }
        if (!hasClosingBracket) return true;
        if (index >= parser.tokens.size()) {
            return false; // Incomplete, treat as character class
        }

        var firstToken = parser.tokens.get(index);

        // Handle different token patterns:
        // Array access (should interpolate):
        //   [$A] -> tokens: $, A, ]
        //   [0] -> tokens: 0, ]  
        //   [-1] -> tokens: -, 1, ]
        // Character class (should NOT interpolate):
        //   [$A-Z] -> tokens: $, A, -, Z, ]
        //   [0-9] -> tokens: 0, -, 9, ]
        //   [a-z] -> tokens: a, -, z, ]

        if (firstToken.text.equals("$")) {
            // Variable case: $A, need to skip both $ and A tokens
            index++; // Skip the $ token
            if (index >= parser.tokens.size()) {
                return false; // Incomplete variable, treat as character class
            }
            var variableNameToken = parser.tokens.get(index);
            index++; // Skip the variable name token
        } else if (firstToken.type == LexerTokenType.NUMBER) {
            // Number case: just skip the number token
            index++;
        } else if (firstToken.text.equals("-")) {
            // Negative number case: skip the - and the following number
            index++; // Skip the - token
            if (index >= parser.tokens.size()) {
                return false; // Incomplete, treat as character class
            }
            var numberToken = parser.tokens.get(index);
            if (numberToken.type != LexerTokenType.NUMBER) {
                return false; // Not a negative number, treat as character class
            }
            index++; // Skip the number token
        } else {
            // If it doesn't start with $, number, or -, it's definitely a character class
            return false;
        }

        if (index >= parser.tokens.size()) {
            return true; // Just [$A], [0], or [-1] - treat as array subscript
        }

        var nextToken = parser.tokens.get(index);

        // If followed by '-', it's a character class range
        if (nextToken.text.equals("-")) {
            return false; // Character class pattern like [$A-Z] or [0-9]
        }

        // If followed by ']', it's a simple array subscript
        if (nextToken.text.equals("]")) {
            return true; // Array subscript like [$A], [0], or [-1]
        }

        // For other cases, default to array subscript behavior
        return true;
    }

}
