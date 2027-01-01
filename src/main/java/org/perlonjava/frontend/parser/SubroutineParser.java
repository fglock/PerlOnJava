package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.backend.bytecode.VariableCollectorVisitor;
import org.perlonjava.backend.jvm.CompiledCode;
import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.backend.jvm.EmitterMethodCreator;
import org.perlonjava.backend.jvm.JavaClassInfo;
import org.perlonjava.frontend.analysis.ConstantFoldingVisitor;
import org.perlonjava.frontend.analysis.TempLocalCountVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.debugger.DebugState;
import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.Universal;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.runtimetypes.*;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.perlonjava.frontend.parser.ParserTables.CORE_PROTOTYPES;
import static org.perlonjava.frontend.parser.ParserTables.INFIX_OP;
import static org.perlonjava.frontend.parser.PrototypeArgs.consumeArgsWithPrototype;
import static org.perlonjava.frontend.parser.SignatureParser.parseSignature;
import static org.perlonjava.frontend.parser.TokenUtils.peek;

public class SubroutineParser {
    private static final AtomicLong FUNCTION_PARAMETERS_INSTALLER_SEQUENCE = new AtomicLong();
    private static final Set<String> STRICT_SUBS_WORD_COMPARISONS = Set.of(
            "eq", "ne", "lt", "gt", "le", "ge", "cmp");

    // Create a static semaphore with 1 permit
    private static final Semaphore semaphore = new Semaphore(1);

    private record PendingLexicalSubInit(OperatorNode declaration, Node assignment) {}
    private static final Map<Parser.LexicalSubWarningFrame, Integer> lexicalSubFrameStartVarIndex =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<Parser.LexicalSubWarningFrame, List<PendingLexicalSubInit>> pendingLexicalSubInits =
            Collections.synchronizedMap(new IdentityHashMap<>());

    /**
     * With apostrophe package separators disabled, a leading quote after
     * {@code sub} starts an expression rather than a package component.
     */
    private static void throwDisabledLeadingApostropheSubError(Parser parser) {
        int quoteIndex = parser.tokenIndex;
        int firstNameIndex = quoteIndex + 1;
        int closingQuoteIndex = firstNameIndex + 1;
        int trailingNameIndex = closingQuoteIndex + 1;
        if (trailingNameIndex >= parser.tokens.size()
                || parser.tokens.get(firstNameIndex).type != LexerTokenType.IDENTIFIER
                || !parser.tokens.get(closingQuoteIndex).text.equals("'")
                || parser.tokens.get(trailingNameIndex).type != LexerTokenType.IDENTIFIER) {
            return;
        }

        var location = parser.ctx.errorUtil.getSourceLocationAccurate(quoteIndex);
        String firstName = parser.tokens.get(firstNameIndex).text;
        String trailingName = parser.tokens.get(trailingNameIndex).text;
        String at = " at " + location.fileName() + " line " + location.lineNumber();
        String message = "Bareword found where operator expected (Missing operator before \""
                + trailingName + "\"?)" + at + ", near \"'" + firstName + "'" + trailingName + "\"\n"
                + "Illegal declaration of anonymous subroutine" + at + ", near \"sub '" + firstName + "'\"\n";
        throw new PerlCompilerException(message);
    }

    /**
     * Parses a subroutine call.
     *
     * @param parser The parser object
     * @return A Node representing the parsed subroutine call.
     */
    static Node parseSubroutineCall(Parser parser, boolean isMethod) {
        // Parse the subroutine name as a complex identifier
        // Alternately, this could be the start of a v-string like v10.20.30
        int currentIndex = parser.tokenIndex;

        String subName = IdentifierParser.parseSubroutineIdentifier(parser);
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("SubroutineCall subName `" + subName + "` package " + parser.ctx.symbolTable.getCurrentPackage());
        if (subName == null) {
            throw new PerlCompilerException(parser.tokenIndex, "Syntax error", parser.ctx.errorUtil);
        }
        // `our sub` may rewrite subName below to its fully qualified package
        // CV.  Keep the spelling from the call site because indirect method
        // syntax dispatches that method name on the following invocant.
        String sourceSubName = subName;

        // Check if this is a standard filehandle that should be treated as a bareword, not a subroutine call
        if (!isMethod && (subName.equals("STDIN") || subName.equals("STDOUT") || subName.equals("STDERR"))) {
            // Return as a simple identifier node, not a subroutine call
            return new IdentifierNode(subName, currentIndex);
        }

        // Check if this is a lexical sub/method (my sub name / my method name)
        // Lexical subs are stored in the symbol table with "&" prefix
        // IMPORTANT: Check lexical sub FIRST, even if the name is a quote-like operator!
        // This allows "my sub y" to shadow the "y///" transliteration operator
        String lexicalKey = "&" + subName;
        SymbolTable.SymbolEntry lexicalEntry = parser.ctx.symbolTable.getSymbolEntry(lexicalKey);
        if (!isMethod && lexicalEntry != null && lexicalEntry.ast() instanceof OperatorNode varNode) {
            // Check if this is an "our sub" - if so, use the stored fully qualified name
            Boolean isOurSub = (Boolean) varNode.getAnnotation("isOurSub");
            if (isOurSub != null && isOurSub) {
                // Use the stored fully qualified name instead of the current package
                String storedFullName = (String) varNode.getAnnotation("fullSubName");
                if (storedFullName != null) {
                    // Replace subName with the fully qualified name and continue with normal package sub lookup
                    subName = storedFullName;
                }
                // Fall through to normal package sub handling below
            } else {
                // This is a lexical sub (my/state) - handle it specially
                LexerToken nextToken = peek(parser);

                // Check if there's a prototype stored for this lexical sub
                String lexicalPrototype = varNode.getAnnotation("prototype") != null ?
                        (String) varNode.getAnnotation("prototype") : null;

                // Use lexical sub when:
                // 1. There are explicit parentheses, OR
                // 2. There's a prototype, OR
                // 3. The next token isn't a bareword identifier (to avoid indirect method call confusion), OR
                // 4. We're parsing a code reference for sort/map/grep (parsingForLoopVariable is true), OR
                // 5. The next token is a statement modifier keyword (if/unless/while/until/for/foreach/when)
                boolean useExplicitParen = nextToken.text.equals("(");
                boolean hasPrototype = lexicalPrototype != null;
                boolean nextIsIdentifier = nextToken.type == LexerTokenType.IDENTIFIER;
                boolean nextIsMethodDereference = nextToken.text.equals("->");
                boolean nextIsStatementModifier = nextIsIdentifier && isStatementModifierKeyword(nextToken.text);
                boolean fileScopeLexicalSub = varNode.getBooleanAnnotation("fileScopeLexicalSub");

                if (useExplicitParen || hasPrototype || !nextIsIdentifier || nextIsStatementModifier
                        || parser.parsingForLoopVariable || fileScopeLexicalSub) {
                    // This is a lexical sub/method - use the hidden variable instead of package lookup
                    // The varNode is the "my $name__lexsub_123" or "my $name__lexmethod_123" variable

                    // Get the hidden variable name for the lexical sub
                    String hiddenVarName = (String) varNode.getAnnotation("hiddenVarName");
                    if (hiddenVarName != null) {
                        boolean runtimeLexicalSub = varNode.getBooleanAnnotation("runtimeLexicalSub");
                        String declaringPackage = (String) varNode.getAnnotation("declaringPackage");
                        String storageName = hiddenVarName;
                        if (!runtimeLexicalSub && declaringPackage != null && !hiddenVarName.contains("::")) {
                            storageName = declaringPackage + "::" + hiddenVarName;
                        }
                        // Get the hidden variable entry from the symbol table for the ID
                        String hiddenVarKey = "$" + hiddenVarName;
                        SymbolTable.SymbolEntry hiddenEntry = parser.ctx.symbolTable.getSymbolEntry(hiddenVarKey);

                        // Always create a fresh variable reference to avoid AST reuse issues
                        OperatorNode dollarOp = new OperatorNode("$",
                                new IdentifierNode(storageName, currentIndex), currentIndex);
                        // Propagate hiddenVarName annotation so that emitters can detect lexical subs
                        dollarOp.setAnnotation("hiddenVarName", hiddenVarName);

                        // Copy the ID from the symbol table entry for state variables
                        if (hiddenEntry != null && hiddenEntry.ast() instanceof OperatorNode hiddenVarNode) {
                            dollarOp.id = hiddenVarNode.id;
                        } else if (varNode.operator.equals("state") && varNode.operand instanceof OperatorNode innerNode) {
                            // Fallback: copy ID from the declaration
                            dollarOp.id = innerNode.id;
                        }

                        // If parsingForLoopVariable is set, we just need the code reference, not a call
                        // This is used by sort/map/grep when parsing the comparison sub
                        if (parser.parsingForLoopVariable) {
                            return dollarOp;
                        }

                        // Parse arguments using prototype if available
                        ListNode arguments;
                        if (nextIsMethodDereference) {
                            arguments = new ListNode(parser.tokenIndex);
                        } else if (useExplicitParen) {
                            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
                            if (hasPrototype) {
                                // Use prototype to parse arguments (already consumed opening paren)
                                arguments = consumeArgsWithPrototype(parser, lexicalPrototype, false);
                                TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
                            } else {
                                List<Node> argList = ListParser.parseList(parser, ")", 0);
                                arguments = new ListNode(argList, parser.tokenIndex);
                            }
                        } else {
                            // No explicit parentheses - parse arguments with prototype (or null for no prototype)
                            // This matches behavior of regular package subs which call consumeArgsWithPrototype
                            arguments = consumeArgsWithPrototype(parser, lexicalPrototype);
                        }

                        // Call the hidden variable directly: $hiddenVar(arguments)
                        // The () operator will handle dereferencing and calling
                        return new BinaryOperatorNode("(",
                                dollarOp,
                                arguments,
                                currentIndex);
                    }
                }
            }
        }

        // Normalize the subroutine name to include the current package
        // If subName already contains "::", it's already fully qualified (e.g., from "our sub")
        String fullName = subName.contains("::")
                ? subName
                : NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
        boolean dynamicCoreGlobalCall = fullName.startsWith("CORE::GLOBAL::");

        // A quoted argument cannot make an unresolved bareword a valid
        // indirect method call under strict subs. Check before creating a
        // pseudo CODE slot, which is only a deferred-resolution placeholder.
        if (!isMethod && !peek(parser).text.equals("(")
                && parser.ctx.symbolTable.isStrictOptionEnabled(
                        org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_SUBS)
                // Quoted Perl strings are tokenized as quote delimiters plus
                // their contents, rather than as a single STRING token.
                && (peek(parser).type == LexerTokenType.STRING
                    || peek(parser).text.equals("'")
                    || peek(parser).text.equals("\""))
                && !CORE_PROTOTYPES.containsKey(subName)
                && !GlobalVariable.existsGlobalCodeRef(fullName)
                && !GlobalVariable.isSubs.getOrDefault(fullName, false)) {
            parser.throwErrorAtToken(currentIndex, "syntax error");
        }

        // Check if we are parsing a method;
        // Otherwise, check that the subroutine exists in the global namespace - then fetch prototype and attributes
        // Special case: For method calls to 'new', don't require existence check (for generated constructors)
        boolean isNewMethod = isMethod && subName.equals("new");
        boolean subExists = isNewMethod;
        String prototype = null;
        List<String> attributes = null;
        RuntimeScalar parseTimeCodeRef = null;
        boolean preserveHashConstantCall = false;
        String prototypeErrorName = fullName;
        if (!isNewMethod && !isMethod) {
            RuntimeScalar codeRef = null;
            if (GlobalVariable.existsGlobalCodeRef(fullName)) {
                codeRef = GlobalVariable.getGlobalCodeRef(fullName);
            } else {
                codeRef = GlobalVariable.createPseudoConstantCodeRef(fullName);
                if (codeRef != null) {
                    subExists = true;
                }
            }
            if (codeRef != null) {
                // CORE::GLOBAL overrides are dynamically replaceable (for
                // example Sub::Uplevel localizes caller). Keep their call
                // sites late-bound instead of retaining a temporary CV
                // compiled from inside that localized scope.
                if (!dynamicCoreGlobalCall) parseTimeCodeRef = codeRef;
                if (codeRef.value instanceof RuntimeCode runtimeCode) {
                    // A lazily generated CORE CV can carry its prototype
                    // through referenceOriginFqn before its RuntimeCode
                    // prototype field is populated. Resolve it the same way
                    // as the Perl prototype() operator so aliased CORE CVs
                    // retain their argument parsing rules at compile time.
                    RuntimeScalar resolvedPrototype = RuntimeCode.prototype(
                            codeRef, parser.ctx.symbolTable.getCurrentPackage());
                    prototype = resolvedPrototype.getDefinedBoolean()
                            ? resolvedPrototype.toString() : null;
                    attributes = runtimeCode.attributes;
                    if (runtimeCode.packageName != null && runtimeCode.subName != null
                            && !runtimeCode.packageName.isEmpty() && !runtimeCode.subName.isEmpty()
                            && !runtimeCode.subName.equals("__ANON__")) {
                        prototypeErrorName = runtimeCode.packageName + "::" + runtimeCode.subName;
                    }
                    subExists = subExists
                            || runtimeCode.subroutine != null
                            || runtimeCode.methodHandle != null
                            || runtimeCode.compilerSupplier != null
                            || runtimeCode.isBuiltin
                            || prototype != null
                            // Forward declarations like `sub foo;` create a RuntimeCode with a non-null
                            // attributes list (possibly empty). Placeholders created implicitly use null.
                            || attributes != null;

                    // `local *time = $coderef` installs a real override in
                    // the live glob.  A later bare `time` in eval STRING is
                    // parsed against that slot and, unless the CV has the
                    // :method attribute, Perl warns that it resolved to the
                    // CORE keyword. A bare forward declaration has the same
                    // ambiguity. Do not diagnose lazily-created placeholders.
                    if (!isMethod && CORE_PROTOTYPES.containsKey(subName)
                            && (GlobalVariable.isSubs.containsKey(fullName)
                                    || (runtimeCode.isDeclared
                                            && runtimeCode.subroutine == null
                                            && runtimeCode.methodHandle == null
                                            && runtimeCode.compilerSupplier == null))
                            && !runtimeCode.isBuiltin
                            // Imported CVs keep the defining package. An
                            // imported Time::HiRes::time, for example, is
                            // deliberately selected over CORE::time.
                            && (runtimeCode.packageName == null
                                    || runtimeCode.packageName.equals(parser.ctx.symbolTable.getCurrentPackage()))
                            // `use subs` is an explicit declaration of a Perl
                            // subroutine with this name, so its later calls are
                            // not ambiguous with the CORE spelling.
                            && !GlobalVariable.subsPragmaDeclarations.containsKey(fullName)
                            // Without feature 'try', these names are ordinary
                            // imported subs (for example, Try::Tiny), not CORE
                            // keywords competing with the call.
                            && !((subName.equals("try") || subName.equals("catch")
                                    || subName.equals("finally"))
                                    && !parser.ctx.symbolTable.isFeatureCategoryEnabled("try"))
                            && (attributes == null || !attributes.contains("method"))) {
                        String location = parser.ctx.errorUtil == null
                                ? ""
                                : parser.ctx.errorUtil.warningLocation(currentIndex);
                        Warnings.warnWithCategory("ambiguous",
                                "Ambiguous call resolved as CORE::" + subName
                                        + "(), qualify as such or use &",
                                location);
                    }

                }
            }
        }
        if (!subExists && !isNewMethod && !isMethod) {
            subExists = GlobalVariable.existsGlobalCodeRefAsScalar(fullName).getBoolean();
        }
        // Exporter can install a placeholder CODE slot for an AUTOLOAD-backed
        // symbol before that subroutine has been materialized.  Such imported
        // names are callable barewords in Perl even though the slot is not yet
        // defined; the interpreter parser must honor the import marker just as
        // it does a concrete or forward-declared CV.
        if (!subExists && !isMethod && GlobalVariable.isSubs.containsKey(fullName)) {
            subExists = true;
        }
        // A first ordinary declaration does not make `name $object` a
        // direct call inside its own body. A previous declaration already
        // sets subExists above. Function::Parameters makes its named
        // declaration available for recursive calls while parsing the body.
        if (!isMethod && parser.compilingSubroutineBodies.contains(fullName)
                && (parser.parsingFunctionParametersDeclaration || !"$".equals(peek(parser).text))) {
            subExists = true;
        }
        boolean prototypeWasPredeclared = prototype != null;
        if (prototype == null) {
            prototype = parser.declaredSubPrototypes.get(fullName);
        }
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("SubroutineCall exists " + subExists + " prototype `" + prototype + "` attributes " + attributes);

        // Function::Parameters makes its declaration-header prototype visible
        // while compiling the same body. Ordinary Perl recursive declarations
        // retain the existing no-prototype behavior.
        if (!isMethod && !prototypeWasPredeclared
                && parser.compilingSubroutineBodies.contains(fullName)
                && !parser.functionParametersDeclaredPrototypes.contains(fullName)) {
            prototype = null;
        }
        boolean prototypeHasGlob = prototype != null && prototype.contains("*");

        // Note: feature-gated core keywords (`try`, `catch`, `finally`) should
        // participate in indirect-object parsing when their feature is *off* —
        // this is how Error.pm's classic
        //     try { ... } catch Error::Simple with { ... }
        // idiom is recognised (parses as `Error::Simple->catch(with {...})`).

        // If a package name follows, it may be indirect-object syntax (INVOCANT->METHOD(LIST)).
        //
        // Do not skip this probe just because the callee has a scalar-leading prototype; that
        // heuristic mis-parsed `new Some::Long::Name LIST` inside a package that defines its own
        // `sub new ($...)` as a direct arity-checked call to the wrong sub (Parse::RecDescent).
        // Perl does not treat `new` specially here — the method bareword is arbitrary.
        //
        // Ambiguous parses rely on the rejection/backtracking logic inside this block.
        if (peek(parser).type == LexerTokenType.IDENTIFIER
                && isValidIndirectMethod(sourceSubName, parser)
                && !prototypeHasGlob) {
            int currentIndex2 = parser.tokenIndex;
            String packageName = IdentifierParser.parseSubroutineIdentifier(parser, true);
            // System.out.println("maybe indirect object: " + packageName + "->" + subName);

            // PERL RULE: Indirect object syntax requires identifier to be a package
            // Check packageExistsCache which is populated when 'package' statement is parsed
            // Note: packageExistsCache uses the package name as-is for packages,
            // and fully qualified names for sub names (e.g., "main::error" not "error")
            boolean explicitPackageDesignator = packageName.length() > 2 && packageName.endsWith("::");
            String cachePackageName = explicitPackageDesignator
                    ? packageName.substring(0, packageName.length() - 2)
                    : packageName;
            Boolean isPackage = GlobalVariable.packageExistsCache.get(cachePackageName);
            // Also check if this is a known sub in the current package (qualified lookup)
            if (isPackage == null && !packageName.contains("::")) {
                String qualifiedName = parser.ctx.symbolTable.getCurrentPackage() + "::" + packageName;
                Boolean qualifiedResult = GlobalVariable.packageExistsCache.get(qualifiedName);
                if (qualifiedResult != null && !qualifiedResult) {
                    isPackage = false;
                }
            }
            LexerToken token = peek(parser);
            // `%{...}` and `%$hashref` start a list argument by dereferencing a hash.  `%`
            // is also an infix operator, but treating it as one here rejects
            // the classic indirect constructor form
            // `new Class %{ $options }, key => value`.
            boolean hashDereferenceArgument = token.text.equals("%")
                    && parser.tokenIndex + 1 < parser.tokens.size()
                    && (parser.tokens.get(parser.tokenIndex + 1).text.equals("{")
                        || parser.tokens.get(parser.tokenIndex + 1).text.equals("$"));
            boolean qualifiedNamedArgument = packageName.contains("::")
                    && token.text.equals("-")
                    && parser.tokenIndex + 1 < parser.tokens.size()
                    && parser.tokens.get(parser.tokenIndex + 1).type == LexerTokenType.IDENTIFIER;
            boolean qualifiedConstantArgument = isQualifiedConstantArgument(parser);
            String fullName1 = NameNormalizer.normalizeVariableName(packageName, parser.ctx.symbolTable.getCurrentPackage());
            boolean isLexicalSub = parser.ctx.symbolTable.getSymbolEntry("&" + packageName) != null;
            // Explicit declarations/imports can precede the actual CODE slot.
            // Count them as known here so `cmp_ok imported_sub(...)` stays a
            // function call instead of being parsed as indirect method syntax.
            boolean isKnownSub = GlobalVariable.isSubs.getOrDefault(fullName1, false);
            if (GlobalVariable.existsGlobalCodeRef(fullName1)) {
                RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(fullName1);
                if (codeRef.value instanceof RuntimeCode runtimeCode) {
                    isKnownSub = isKnownSub
                            || runtimeCode.isDeclared
                            || runtimeCode.subroutine != null
                            || runtimeCode.methodHandle != null
                            || runtimeCode.compilerSupplier != null
                            || runtimeCode.isBuiltin
                            || runtimeCode.prototype != null
                            || runtimeCode.attributes != null;
                }
            }

            // Reject if:
            // 1. Explicitly marked as non-package (false in cache), OR
            // 2. Unknown package (null) AND unknown subroutine (!isKnownSub) AND followed by '('
            //    AND name is not package-qualified (no ::) - this is a function call like mycan(...)
            // 3. Calling sub exists AND qualified name with '()' AND NOT a known package
            //    — then it's a function call like: is MojoMonkeyTest::bar(), "bar"
            //    But if the qualified name IS a known package (isPackage==true), treat as
            //    indirect object: new LWP::UserAgent() → LWP::UserAgent->new()
            // Allow if:
            // - Marked as package (true), OR
            // - Unknown (null) but NOT followed by '(' - like 'new NonExistentClass'
            boolean qualifiedNewClass = sourceSubName.equals("new")
                    && packageName.contains("::")
                    && !packageName.endsWith("::");
            if ((isPackage != null && !isPackage && !qualifiedNewClass && !explicitPackageDesignator)
                    || (isPackage == null && !isKnownSub && token.text.equals("(") && !packageName.contains("::") && subExists)
                    || (subExists && packageName.contains("::") && token.text.equals("(")
                        && !(isPackage != null && isPackage)
                        && !explicitPackageDesignator
                        // Inside a named `new` method, a qualified class may be
                        // declared later in the file. Keep it as indirect
                        // constructor syntax instead of parsing it as a direct
                        // call to the current `new` subroutine.
                        && !sourceSubName.equals("new"))
                    // If the method name is a known subroutine and the invocant
                    // candidate is an unknown bareword followed by a list boundary,
                    // Perl keeps the direct sub call: `foo Bar, baz` is
                    // `foo("Bar", "baz")`, not `Bar->foo(), "baz"`. If Bar is a
                    // known package we still accept indirect-object syntax above.
                    || (subExists && isPackage == null && !isKnownSub
                        && isDirectBarewordArgumentBoundary(token) && !qualifiedNewClass && !explicitPackageDesignator)
                    // A known scalar-leading multi-argument prototype makes an
                    // unqualified bareword followed by a scalar sigil an
                    // ordinary first argument (for example, `is blessed $obj,
                    // $class`). Keep the indirect constructor probe for `new`,
                    // whose class-name syntax is intentionally ambiguous here.
                    || (subExists && isPackage == null && !isKnownSub
                        && prototype != null && prototype.length() > 1
                        && prototype.charAt(0) == '$'
                        && !sourceSubName.equals("new")
                        && !packageName.contains("::")
                        && token.type == LexerTokenType.OPERATOR
                        && token.text.equals("$"))
                    // If packageName is not a known class and the next token is itself a
                    // bareword identifier, then `packageName` is more likely a method name
                    // (e.g. `new`) rather than a class — and the inner `packageName IDENT`
                    // pair is the real indirect-object call. So reject the outer form.
                    // Example: `myfunc new Foo (4,5)` should parse as `myfunc(Foo->new(4,5))`,
                    // NOT as `new->myfunc(Foo(4,5))`.
                    // Only reject when the outer `subName` is itself a known sub — otherwise we'd
                    // wrongly reject the legitimate top-level case
                    // `new HTTP::Request GET => $url` where `subName=new` is not declared and
                    // `packageName=HTTP::Request` followed by IDENTIFIER `GET` is just the
                    // method's first list-arg.
                    || (subExists && isPackage == null && !isKnownSub && !explicitPackageDesignator && token.type == LexerTokenType.IDENTIFIER)) {
                parser.tokenIndex = currentIndex2;
            } else {
                // A method dereference makes this unambiguously an indirect
                // constructor expression: `new Unknown::Class->method()` is
                // `Unknown::Class->new()->method()`.  Perl must accept it even
                // when the class is not loaded, since the enclosing subroutine
                // might never be invoked (for example platform-specific code).
                if (sourceSubName.equals("new") && token.text.equals("->")) {
                    return makeIndirectCall(parser,
                            indirectObjectPackageNode(packageName, sourceSubName, currentIndex2),
                            sourceSubName, new ListNode(currentIndex), currentIndex2, currentIndex);
                }
                // Not a known subroutine, check if it's valid indirect object syntax
                if ((!isKnownSub || qualifiedNewClass || explicitPackageDesignator)
                        && !isLexicalSub && isValidIndirectMethod(packageName)) {
                    if (!(token.text.equals("->") || token.text.equals("=>")
                            || (INFIX_OP.contains(token.text) && !qualifiedNamedArgument
                                && !hashDereferenceArgument && !qualifiedConstantArgument))) {
                        // System.out.println("  package loaded: " + packageName + "->" + subName);

                        ListNode arguments;
                        if (token.text.equals(",")) {
                            arguments = new ListNode(currentIndex);
                        } else {
                            arguments = consumeArgsWithPrototype(parser, "@");
                        }
                        return makeIndirectCall(parser,
                                indirectObjectPackageNode(packageName, sourceSubName, currentIndex2),
                                sourceSubName, arguments, currentIndex2, currentIndex);
                    }
                    // Followed by an infix operator (e.g. `new Foo or die`,
                    // `new Foo && bar`) or a statement terminator: parse as a
                    // zero-arg indirect-object call `Class->method()` and let
                    // the outer parser handle the operator.
                    //
                    // Be conservative about which operators trigger this:
                    // limit to logical/comparison operators (idiomatic after a
                    // method call) and statement terminators. Arithmetic
                    // operators (`+`, `-`, `*`, …) are excluded because the
                    // identifier parser converts a trailing `'` into a `::`
                    // package separator (so `eval'1+2'` becomes packageName
                    // `eval::1` followed by `+`); blindly accepting `+` here
                    // would mis-parse that idiom as `eval::1->f()` and leave
                    // the rest of the expression dangling.
                    boolean isSafeInfix =
                            token.text.equals("or")
                            || token.text.equals("and")
                            || token.text.equals("xor")
                            || token.text.equals("not")
                            || token.text.equals("||")
                            || token.text.equals("&&")
                            || token.text.equals("//")
                            || token.text.equals("==")
                            || token.text.equals("!=")
                            || token.text.equals("===")
                            || token.text.equals("!==")
                            || token.text.equals("<=>")
                            || token.text.equals("eq")
                            || token.text.equals("ne")
                            || token.text.equals("equ")
                            || token.text.equals("neu")
                            || token.text.equals("cmp")
                            || token.text.equals("<")
                            || token.text.equals(">")
                            || token.text.equals("<=")
                            || token.text.equals(">=")
                            || token.text.equals("lt")
                            || token.text.equals("gt")
                            || token.text.equals("le")
                            || token.text.equals("ge");
                    boolean isTerminator =
                            token.text.equals(";")
                            || token.text.equals(")")
                            || token.text.equals("}")
                            || token.text.equals("]")
                            || token.text.equals(",")
                            || token.text.equals("?")
                            || token.text.equals(":")
                            || token.type == LexerTokenType.EOF;
                    if (isSafeInfix || isTerminator) {
                        return makeIndirectCall(parser,
                                indirectObjectPackageNode(packageName, sourceSubName, currentIndex2),
                                sourceSubName, new ListNode(currentIndex), currentIndex2, currentIndex);
                    }
                }

                // backtrack
                parser.tokenIndex = currentIndex2;
            }
        }

        // Handle indirect object syntax with variable class: new $type $arg -> $type->new($arg)
        // This is similar to the IDENTIFIER case above, but for variable class names.
        // A locally defined `new` can also be the method name here, as in a
        // constructor that loads a storage class before calling its constructor.
        // The legacy Error.pm form `catch $class with { ... }` remains an
        // indirect method call even when the core `try` feature is enabled;
        // the core catch grammar requires a parenthesized exception variable.
        boolean dynamicCatchClass = subName.equals("catch");
        if ((!subExists || dynamicCatchClass || subName.equals("new"))
                && peek(parser).text.equals("$")
                && (dynamicCatchClass || isValidIndirectMethod(subName)) && !prototypeHasGlob) {
            int currentIndex2 = parser.tokenIndex;
            // Parse the variable that holds the class name
            // Set flag so Variable.parseVariable allows ( after the variable
            boolean savedParsingIndirectObject = parser.parsingIndirectObject;
            parser.parsingIndirectObject = true;
            Node classVar = ParsePrimary.parsePrimary(parser);
            parser.parsingIndirectObject = savedParsingIndirectObject;
            if (classVar != null) {
                LexerToken nextTok = peek(parser);
                // Check this isn't actually a binary operator like $type + 1
                if (!(nextTok.text.equals("->") || nextTok.text.equals("=>") || INFIX_OP.contains(nextTok.text))) {
                    // Parse arguments for the method call
                    ListNode arguments;
                    if (nextTok.text.equals(",") || nextTok.text.equals(";") ||
                            nextTok.text.equals(")") || nextTok.text.equals("}") ||
                            nextTok.type == LexerTokenType.EOF) {
                        // No arguments after class variable
                        arguments = new ListNode(currentIndex);
                    } else {
                        // Parentheses after the invocant group the first argument
                        // expression within the indirect method's argument list.
                        arguments = consumeArgsWithPrototype(parser, "@", false);
                    }
                    // Create method call: $classVar->method(args)
                    return makeIndirectCall(parser, classVar, subName, arguments,
                            currentIndex2, currentIndex);
                }
                // Not indirect object syntax - backtrack
                parser.tokenIndex = currentIndex2;
            }
        }

        // Create an identifier node for the subroutine name
        IdentifierNode nameNode = new IdentifierNode(subName, parser.tokenIndex);

        if (subName.startsWith("v") && subName.matches("^v\\d+$")) {
            if (parser.tokens.get(parser.tokenIndex).text.equals(".") || !subExists) {
                return StringParser.parseVstring(parser, subName, currentIndex);
            }
        }

        // Check if the subroutine call has parentheses
        boolean hasParentheses = peek(parser).text.equals("(");
        // A qualified package name immediately followed by `->` is a class
        // invocant even when a same-named subroutine exists. Perl parses
        // `Foo::Bar->new` as a method call on the package string; calling
        // Foo::Bar first can accidentally recurse forever.
        String qualifiedInvocant = subName.endsWith("::")
                ? subName.substring(0, subName.length() - 2) : subName;
        String qualifiedSubPackage = subName.contains("::")
                ? subName.substring(0, subName.lastIndexOf("::")) : "";
        boolean subIsInCurrentPackage = parser.ctx.symbolTable.getCurrentPackage().equals(qualifiedSubPackage);
        if (!isMethod && (!subExists || subIsInCurrentPackage)
                && subName.contains("::") && peek(parser).text.equals("->")
                && (Boolean.TRUE.equals(GlobalVariable.packageExistsCache.get(qualifiedInvocant))
                        || packageDeclaredInSource(parser, qualifiedInvocant))) {
            return new StringNode(qualifiedInvocant, currentIndex);
        }
        if (!subExists && !hasParentheses) {
            // `import Package /pattern/` is Perl's indirect method form of
            // `Package->import(/pattern/)`. The package token is the
            // invocant, and a slash-delimited expression may begin its args.
            if (subName.equals("import")
                    && peek(parser).type == LexerTokenType.IDENTIFIER
                    && hasQualifiedImportSlashArgument(parser)) {
                int invocantIndex = parser.tokenIndex;
                String packageName = IdentifierParser.parseSubroutineIdentifier(parser);
                Node invocant = new StringNode(packageName, invocantIndex);
                ListNode arguments = consumeArgsWithPrototype(parser, "@");
                return makeIndirectCall(parser, invocant, "import", arguments,
                        currentIndex, invocantIndex);
            }

            // Perl allows calling not-yet-declared subs without parentheses when the
            // following token is not an identifier (e.g. `skip "msg", 2;`).
            // This is heavily used by the perl5 test harness (test.pl) inside SKIP/TODO blocks.
            // Keep indirect method call disambiguation for the identifier-followed case.
            // IMPORTANT: do not apply this heuristic for method calls (`->method`) because
            // it can misparse expressions like `$obj->method ? 0 : 1`.
            if (isMethod) {
                return parseIndirectMethodCall(parser, nameNode);
            }
            LexerToken nextTok = peek(parser);
            // An unresolved bareword followed by a number is not an
            // unparenthesized call. Perl diagnoses the missing infix operator
            // before it can become a runtime undefined-subroutine call.
            if (nextTok.type == LexerTokenType.NUMBER) {
                throwNumberAfterBarewordDiagnostic(parser, sourceSubName, currentIndex, nextTok);
            }
            boolean terminator = nextTok.text.equals(";")
                    || nextTok.text.equals("}")
                    || nextTok.text.equals(")")
                    || nextTok.text.equals("]")
                    || nextTok.text.equals(",")
                    || nextTok.type == LexerTokenType.EOF;
            // Word-operators (eq, ne, lt, gt, le, ge, cmp, x, isa, and, or,
            // xor, …) are produced by the lexer as IDENTIFIER tokens but are
            // listed in INFIX_OP.  Accept both OPERATOR and IDENTIFIER token
            // types here so a bareword like `Foo::Bar::` followed by one of
            // them is not mistaken for a sub call consuming the word
            // operator as its first argument.
            boolean infixOp = (nextTok.type == LexerTokenType.OPERATOR
                    || nextTok.type == LexerTokenType.IDENTIFIER)
                    && (INFIX_OP.contains(nextTok.text)
                    || nextTok.text.equals("?")
                    || nextTok.text.equals(":"));
            if (!subName.contains("::")
                    && STRICT_SUBS_WORD_COMPARISONS.contains(nextTok.text)
                    && parser.ctx.symbolTable.isStrictOptionEnabled(
                    org.perlonjava.runtime.perlmodule.Strict.HINT_STRICT_SUBS)) {
                parser.throwErrorAtToken(currentIndex,
                        "Bareword \"" + sourceSubName
                                + "\" not allowed while \"strict subs\" in use");
            }
            if (!terminator
                    && !infixOp
                    && (nextTok.type != LexerTokenType.IDENTIFIER
                        || (hasFatCommaArgumentStart(parser)
                            || subName.contains("::")
                            && !nextTok.text.equals("or")
                            && !nextTok.text.equals("and")
                            && !nextTok.text.equals("not")
                            && !nextTok.text.equals("if")
                            && !nextTok.text.equals("unless")
                            && !nextTok.text.equals("while")
                            && !nextTok.text.equals("until")
                            && !nextTok.text.equals("for")
                            && !nextTok.text.equals("foreach")
                            && !nextTok.text.equals("when")))
                    && !nextTok.text.equals("->")
                    && !nextTok.text.equals("=>")) {
                // Check if this looks like indirect object syntax: method $object args.
                // A comma immediately after the invocant ends the method call in
                // forms such as `release $ctx, V`; whitespace-separated values
                // after the invocant are the method's own arguments.
                if (nextTok.text.equals("$")) {
                    // First consume only the invocant so the following token can
                    // distinguish method arguments from an outer comma list.
                    ListNode objectArg = consumeArgsWithPrototype(parser, "$");
                    if (objectArg.elements.size() > 0) {
                        Node firstArg = objectArg.elements.get(0);
                        List<Node> leadingMethodArguments = new ArrayList<>();
                        Node object = firstArg;
                        // A leading `+` on a whitespace-separated method
                        // argument is parsed as infix addition while the
                        // scalar prototype consumes the invocant. Recover
                        // the invocant and that argument for forms such as
                        // `union $set +[1, 2]`.
                        if (firstArg instanceof BinaryOperatorNode addition
                                && addition.operator.equals("+")
                                && addition.left instanceof OperatorNode leftScalar
                                && leftScalar.operator.equals("$")) {
                            object = addition.left;
                            leadingMethodArguments.add(addition.right);
                        }
                        if (object instanceof OperatorNode opNode && opNode.operator.equals("$")) {
                            LexerToken afterObject = peek(parser);
                            boolean noMethodArguments = afterObject.type == LexerTokenType.EOF
                                    || afterObject.text.equals(",")
                                    || afterObject.text.equals(";")
                                    || afterObject.text.equals("=>")
                                    || afterObject.text.equals("->")
                                    || ParserTables.LIST_TERMINATORS.contains(afterObject.text);
                            if (!noMethodArguments) {
                                leadingMethodArguments.addAll(
                                        consumeArgsWithPrototype(parser, "@").elements);
                            }
                            ListNode methodArguments = new ListNode(leadingMethodArguments, currentIndex);
                            return makeIndirectCall(parser, object, nameNode.name, methodArguments,
                                    currentIndex, currentIndex);
                        }
                    }
                    // Not indirect object syntax - treat the parsed arg as a regular call
                    return new BinaryOperatorNode("(",
                            new OperatorNode("&", nameNode, currentIndex),
                            objectArg,
                            currentIndex);
                }

                // If the next token is "{", this is indirect object syntax when sub doesn't exist.
                // Perl parses "unknownmethod { expr } args" as "(expr)->unknownmethod(args)"
                // The block is evaluated and its result becomes the method invocant.
                // Any following expressions become arguments to the method call.
                if (nextTok.text.equals("{")) {
                    // `SUPER::method { LIST } MORE` takes its receiver from
                    // the first value of the complete braced/trailing list.
                    // Preserve that dynamic list shape for both backends;
                    // RuntimeCode extracts its first value immediately before
                    // ordinary SUPER dispatch.
                    if (subName.startsWith("SUPER::")) {
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
                        List<Node> methodArgs = new ArrayList<>();
                        if (!peek(parser).text.equals("}")) {
                            Node blockExpr = ParseBlock.parseBlock(parser);
                            if (blockExpr instanceof BlockNode block
                                    && block.elements.size() == 1
                                    && block.elements.getFirst() instanceof ListNode list) {
                                methodArgs.addAll(list.elements);
                            } else {
                                methodArgs.add(blockExpr);
                            }
                        }
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                        methodArgs.addAll(consumeArgsWithPrototype(parser, "@").elements);
                        String qualifiedSuper = parser.ctx.symbolTable.getCurrentPackage()
                                + "::" + subName;
                        Node methodCall = new BinaryOperatorNode("(",
                                new IdentifierNode(RuntimeCode.firstArgumentMethodName(qualifiedSuper), currentIndex),
                                new ListNode(methodArgs, currentIndex), currentIndex);
                        return new BinaryOperatorNode("->", new StringNode("", currentIndex),
                                methodCall, currentIndex);
                    }
                    // A known subroutine followed by a block is the common
                    // callback form, e.g. Test::Fatal's
                    //     exception { compile()->(1) }
                    // The braces introduce an anonymous CODE argument; they
                    // are not an indirect-object invocant.  Without this
                    // distinction the parser associates the inner ->() call
                    // with the outer exception call and passes the callback's
                    // argument to exception itself.
                    if (subExists) {
                        int callbackHintHashId = HintHashRegistry.snapshotCurrentHintHash();
                        CompilerFlagNode callbackDefinitionFlags =
                                StatementParser.callbackDefinitionFlags(parser, callbackHintHashId);
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
                        Node callbackBody = ParseBlock.parseBlock(parser);
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                        if (callbackDefinitionFlags != null && callbackBody instanceof BlockNode block) {
                            block.elements.add(0, callbackDefinitionFlags);
                        }
                        Node callback = new SubroutineNode(null, null, null,
                                callbackBody, false, currentIndex);
                        List<Node> callbackArguments = new ArrayList<>();
                        callbackArguments.add(callback);
                        String blockPrototype = prototype;
                        if (blockPrototype != null && blockPrototype.startsWith("(")
                                && blockPrototype.endsWith(")")) {
                            blockPrototype = blockPrototype.substring(1, blockPrototype.length() - 1);
                        }
                        if (blockPrototype != null && blockPrototype.startsWith("&")) {
                            callbackArguments.addAll(consumeArgsWithPrototype(
                                    parser, blockPrototype.substring(1)).elements);
                        }
                        ListNode arguments = new ListNode(callbackArguments, currentIndex);
                        return new BinaryOperatorNode("(",
                                new OperatorNode("&", nameNode, currentIndex),
                                arguments,
                                currentIndex);
                    }

                    // Consume the opening brace
                    TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
                    // An empty brace pair is a hash-reference invocant, not
                    // an empty statement block.  Thus `method {} {...}` must
                    // report an unblessed reference rather than undef.
                    Node blockExpr;
                    if (peek(parser).text.equals("}")) {
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                        blockExpr = new HashLiteralNode(List.of(), currentIndex);
                    } else {
                        // Parse the block as an expression - it will be evaluated at runtime
                        // to determine the invocant (class/object) for the method call
                        blockExpr = ParseBlock.parseBlock(parser);
                        if (peek(parser).type == LexerTokenType.EOF) {
                            parser.throwMissingRightCurlyOrSquareBracketError();
                        }
                        // Consume the closing brace
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                    }
                    
                    // Parse any additional arguments after the block.
                    ListNode arguments = consumeArgsWithPrototype(parser, "@");

                    Node invocant = blockExpr;
                    if (blockExpr instanceof BlockNode block
                            && block.elements.size() == 1
                            && block.elements.getFirst() instanceof ListNode list
                            && !list.elements.isEmpty()) {
                        invocant = list.elements.getFirst();
                        List<Node> methodArgs = new ArrayList<>();
                        methodArgs.addAll(list.elements.subList(1, list.elements.size()));
                        methodArgs.addAll(arguments.elements);
                        arguments = new ListNode(methodArgs, currentIndex);
                    }

                    // Create method call: invocant->method(args)
                    BinaryOperatorNode indirectBlockCall = (BinaryOperatorNode) makeIndirectCall(
                            parser, invocant, subName, arguments, currentIndex, currentIndex);
                    indirectBlockCall.setAnnotation("indirectBlockMethod", true);
                    return indirectBlockCall;
                }

                ListNode arguments = consumeArgsWithPrototype(parser, "@");

                return new BinaryOperatorNode("(",
                        new OperatorNode("&", nameNode, currentIndex),
                        arguments,
                        currentIndex);
            }
            return parseIndirectMethodCall(parser, nameNode);
        }

        // Save the current subroutine context
        String previousSubroutine = parser.ctx.symbolTable.getCurrentSubroutine();

        try {
            // Set the subroutine being called for error messages
            parser.ctx.symbolTable.setCurrentSubroutine(prototypeErrorName);

            // Handle the parameter list for the subroutine call
            ListNode arguments;
            if (peek(parser).text.equals("->")) {
                // method call without parentheses
                arguments = new ListNode(parser.tokenIndex);
            } else if (isMethod) {
                // FUNDAMENTAL PERL RULE: Method calls NEVER check prototypes!
                // This applies to ALL method calls (using ->), not just constructors.
                // Prototypes are only enforced for direct subroutine calls.
                // Parse arguments directly without any prototype restrictions.
                if (peek(parser).text.equals("(")) {
                    TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
                    // ListParser.parseList returns List<Node>, wrap it in ListNode
                    // IMPORTANT: parseList consumes the closing delimiter ")" internally
                    List<Node> argList = ListParser.parseList(parser, ")", 0);
                    arguments = new ListNode(argList, parser.tokenIndex);
                    // DO NOT consume ")" again - parseList already did it
                } else {
                    // No parentheses, no arguments
                    arguments = new ListNode(parser.tokenIndex);
                }
            } else {
                // Direct subroutine calls DO check prototypes
                // A malformed underscore placement is permitted at declaration
                // time so `warnings 'illegalproto'` can report it, but Perl
                // rejects an actual call through that prototype.
                if (hasMalformedUnderscorePrototype(prototype)) {
                    parser.throwCleanError("Malformed prototype for " + prototypeErrorName
                            + ": " + prototype);
                }
                arguments = consumeArgsWithPrototype(parser, prototype);
            }

            // BEGIN::Lift attaches a custom parser to an otherwise ordinary
            // stub CV. Its XS callback parses the argument list into a thunk,
            // calls the registered handler immediately, and emits no runtime
            // op. Reproduce that behavior at the AST boundary where the full
            // argument expression is available but has not entered runtime.
            RuntimeScalar liftedHandler = org.perlonjava.runtime.perlmodule.BEGINLift.handlerFor(parseTimeCodeRef);
            if (!isMethod && liftedHandler != null) {
                RuntimeList compileTimeArgs = SpecialBlockParser.runSpecialBlock(
                        parser, "BEGIN", arguments, RuntimeContextType.LIST);
                RuntimeCode thunk = new RuntimeCode((ignored, ignoredCtx) -> compileTimeArgs, null);
                RuntimeArray handlerArgs = new RuntimeArray();
                RuntimeArray.push(handlerArgs, new RuntimeScalar(thunk));
                RuntimeCode.apply(liftedHandler, handlerArgs, RuntimeContextType.VOID);
                ListNode noop = new ListNode(currentIndex);
                noop.setAnnotation("compileTimeOnly", true);
                return noop;
            }

            // Rewrite and return the subroutine call as `&name(arguments)`
            OperatorNode codeRefNode = new OperatorNode("&", nameNode, currentIndex);
            codeRefNode.setAnnotation("directNamedCallName", fullName);
            // A core keyword without a visible Perl override is not a named
            // subroutine call.  In particular, routing `chop <DATA>` through
            // the direct-CV path materializes main::chop and turns DATA into
            // an unopened indirect handle.  Keep the ordinary core-operator
            // path unless a real subroutine shadows the keyword.
            boolean unshadowedCoreBuiltin = !isMethod
                    && CORE_PROTOTYPES.containsKey(subName)
                    && parseTimeCodeRef == null
                    && !dynamicCoreGlobalCall
                    && !GlobalVariable.isSubs.containsKey(fullName);
            if (!unshadowedCoreBuiltin) {
                codeRefNode.setAnnotation("directNamedCall", true);
                int separator = fullName.lastIndexOf("::");
                if (separator >= 0 && !"new".equals(subName)) {
                    String packageName = fullName.substring(0, separator);
                    RuntimeCode resolvedCode = parseTimeCodeRef != null
                            && parseTimeCodeRef.value instanceof RuntimeCode code
                                    ? code : null;
                    // Imported CVs keep their defining package. An imported
                    // function in a class body is still a function call; do
                    // not attach the current class as method-call metadata to
                    // its call site merely because its alias is in that class.
                    boolean belongsToCurrentPackage = resolvedCode == null
                            || resolvedCode.packageName == null
                            || packageName.equals(resolvedCode.packageName);
                    if (ClassRegistry.isClass(packageName) && belongsToCurrentPackage) {
                        codeRefNode.setAnnotation("directClassMethod", packageName);
                    }
                }
            }
            if (!isMethod && parseTimeCodeRef == null && !unshadowedCoreBuiltin
                    && !dynamicCoreGlobalCall) {
                // Perl allocates and pins the call site's GV while parsing an
                // unresolved direct call. A later BEGIN-time typeglob alias
                // fills that same placeholder, so deleting the visible stash
                // entry afterwards does not invalidate the compiled call.
                // Do this before lazy sub-body emission; waiting until emission
                // can be too late when top-level code has already deleted the
                // helper (CPAN::Meta::YAML's private refaddr is one example).
                parseTimeCodeRef = GlobalVariable.getGlobalCodeRefForFreshLookup(fullName);
            }
            if (parseTimeCodeRef != null) {
                Object target = parseTimeCodeRef.value;
                if (target instanceof RuntimeCode constantCode
                        && isHashReferenceConstant(constantCode)
                        && parser.ctx.symbolTable.getCurrentSubroutine() != null
                        && !parser.ctx.symbolTable.getCurrentSubroutine().isEmpty()) {
                    // A named body may be emitted only when first called,
                    // after runtime has executed `undef *CONSTANT`. Keep the
                    // constant CV captured by this body independent from the
                    // mutable CODE slot so hash-reference constants retain
                    // their compile-time value on both backends.
                    parseTimeCodeRef = new RuntimeScalar(constantCode.cloneForClosure());
                    target = parseTimeCodeRef.value;
                    preserveHashConstantCall = true;
                }
                boolean directConstantCall = !isMethod && arguments.elements.isEmpty()
                        && prototype != null && (prototype.isEmpty() || "()".equals(prototype))
                        && target instanceof RuntimeCode code
                        && (code.isConstantCv || code.constantValue != null);
                if (directConstantCall) {
                    // Constants selected during parsing keep the original CV
                    // when the mutable package slot is replaced at runtime.
                    codeRefNode.setAnnotation("directConstantCall", true);
                }
                boolean knownAtParseTime = target instanceof RuntimeCode runtimeCode
                        && (runtimeCode.defined() || runtimeCode.isDeclared);
                codeRefNode.setAnnotation("subroutineKnownAtParseTime", knownAtParseTime);
                // The parser's class registry is intentionally compile-time
                // state.  Preserve the declaring-class identity on this
                // call site's CV now, before execution switches to its own
                // runtime state.
                int separator = fullName.lastIndexOf("::");
                if (separator >= 0 && parseTimeCodeRef.value instanceof RuntimeCode code) {
                    String packageName = fullName.substring(0, separator);
                    if (!"new".equals(code.subName) && code.isClassMethod) {
                        code.isClassMethod = true;
                        code.declaringClass = packageName;
                        codeRefNode.setAnnotation("directClassMethod", packageName);
                    }
                }
                codeRefNode.setAnnotation("parseTimeCodeRef", parseTimeCodeRef);
                if (codeRefNode.getBooleanAnnotation("directNamedCall")
                        && parseTimeCodeRef.type == RuntimeScalarType.CODE
                        && parseTimeCodeRef.value instanceof RuntimeCode parseTimeCode
                        && (directConstantCall || parseTimeCode.defined())) {
                    // A generated closure may be emitted after compile-time
                    // namespace cleanup has removed this imported CV's stash
                    // entry. Keep the parse-time target owned until its
                    // compiled callsite takes over, as for explicit &name calls.
                    codeRefNode.setAnnotation("retainTargetIfDeletedBeforeCallsiteInstall", true);
                    codeRefNode.setAnnotation("deferredDirectCallTarget",
                            GlobalVariable.snapshotDeferredDirectCallTarget(parseTimeCodeRef));
                }
                if (parseTimeCodeRef.value instanceof RuntimeCode code
                        && RuntimeCode.isLvalueCode(code)) {
                    codeRefNode.setAnnotation("directLvalueCall", true);
                }
            }
            if (preserveHashConstantCall) {
                codeRefNode.setAnnotation("preserveHashConstantCall", true);
            }
            BinaryOperatorNode call = new BinaryOperatorNode("(",
                    codeRefNode,
                    arguments,
                    currentIndex);
            if (arguments.getBooleanAnnotation("prototypeUnarySlashFollows")) {
                call.setAnnotation("prototypeUnarySlashFollows", true);
            }
            if (!isMethod && prototype == null && arguments.getIndex() > currentIndex
                    && endsWithCallbackLiteral(arguments)) {
                // A terminal callback in a data literal advances Perl's
                // caller location to the token completing the argument list.
                call.setAnnotation("callerLineTokenOverride", arguments.getIndex());
            }
            return call;
        } finally {
            // Restore the previous subroutine context
            parser.ctx.symbolTable.setCurrentSubroutine(previousSubroutine);
        }
    }

    private static boolean endsWithCallbackLiteral(ListNode arguments) {
        if (arguments.elements.isEmpty()) return false;
        List<Node> elements = switch (arguments.elements.getLast()) {
            case ArrayLiteralNode array -> array.elements;
            case HashLiteralNode hash -> hash.elements;
            default -> List.of();
        };
        return !elements.isEmpty() && elements.getLast() instanceof SubroutineNode callback
                && callback.name == null && !callback.useTryCatch;
    }

    private static void throwNumberAfterBarewordDiagnostic(Parser parser, String subName,
                                                            int subNameIndex, LexerToken number) {
        ErrorMessageUtil.SourceLocation location =
                parser.ctx.errorUtil.getSourceLocationAccurate(subNameIndex);
        String near = subName + " " + number.text;
        String at = " at " + location.fileName() + " line " + location.lineNumber()
                + ", near \"" + near + "\"\n";
        throw new PerlParserException(
                "Number found where operator expected (Do you need to predeclare \""
                        + subName + "\"?)" + at + "syntax error" + at);
    }

    private static boolean isHashReferenceConstant(RuntimeCode code) {
        if (code.constantValue == null || code.constantValue.elements.size() != 1
                || !(code.constantValue.elements.getFirst() instanceof RuntimeScalar value)) {
            return false;
        }
        while (value.type == RuntimeScalarType.READONLY_SCALAR
                && value.value instanceof RuntimeScalar inner) {
            value = inner;
        }
        return value.type == RuntimeScalarType.HASHREFERENCE
                && value.value instanceof RuntimeHash;
    }

    private static boolean isValidIndirectMethod(String subName) {
        return isValidIndirectMethod(subName, null);
    }

    private static Node indirectObjectPackageNode(String packageName, String methodName, int tokenIndex) {
        // In `new Package::Class`, Perl treats the qualified invocant as the
        // class-name string even when that package has not been loaded yet.
        // Treating it as an IdentifierNode makes strict-subs reject it while a
        // lazily compiled method body is resolved before the class is loaded.
        if (methodName.equals("new") && packageName.contains("::") && !packageName.endsWith("::")) {
            return new StringNode(packageName, tokenIndex);
        }
        return new IdentifierNode(packageName, tokenIndex);
    }

    /**
     * An unresolved call followed by a bareword fat-comma key is an ordinary
     * unparenthesized subroutine call, as in {@code recursive value => $x}.
     * The lookahead distinguishes it from indirect-object syntax where the
     * first bareword is the invocant.
     */
    private static boolean hasFatCommaArgumentStart(Parser parser) {
        int index = parser.tokenIndex + 1;
        while (index < parser.tokens.size()
                && (parser.tokens.get(index).type == LexerTokenType.WHITESPACE
                    || parser.tokens.get(index).type == LexerTokenType.NEWLINE)) {
            index++;
        }
        return index < parser.tokens.size() && parser.tokens.get(index).text.equals("=>");
    }

    private static boolean hasQualifiedImportSlashArgument(Parser parser) {
        int index = parser.tokenIndex;
        if (index >= parser.tokens.size()
                || parser.tokens.get(index).type != LexerTokenType.IDENTIFIER) return false;
        index++;
        boolean qualified = false;
        while (index + 1 < parser.tokens.size()
                && parser.tokens.get(index).text.equals("::")
                && parser.tokens.get(index + 1).type == LexerTokenType.IDENTIFIER) {
            qualified = true;
            index += 2;
        }
        if (!qualified) return false;
        index = Whitespace.skipWhitespace(parser, index, parser.tokens);
        return index < parser.tokens.size() && parser.tokens.get(index).text.equals("/");
    }

    private static boolean packageDeclaredInSource(Parser parser, String packageName) {
        List<LexerToken> tokens = parser.tokens;
        for (int i = 0; i < tokens.size(); i++) {
            LexerToken token = tokens.get(i);
            if (token.type != LexerTokenType.IDENTIFIER || !token.text.equals("package")) continue;

            int index = Whitespace.skipWhitespace(parser, i + 1, tokens);
            StringBuilder candidate = new StringBuilder();
            while (index < tokens.size()) {
                LexerToken part = tokens.get(index);
                if (part.type == LexerTokenType.IDENTIFIER) {
                    candidate.append(part.text);
                } else if (part.type == LexerTokenType.OPERATOR && part.text.equals("::")) {
                    candidate.append("::");
                } else {
                    break;
                }
                index++;
            }
            if (candidate.toString().equals(packageName)) return true;
        }
        return false;
    }

    private static boolean isValidIndirectMethod(String subName, Parser parser) {
        if (subName.startsWith("CORE::")) return false;
        // `method` is a feature-gated declaration keyword, but it also has
        // legacy meaning in `method Package LIST` indirect-call syntax.
        // StatementResolver has already claimed actual declarations, so this
        // remaining spelling must be eligible for indirect dispatch.
        if (subName.equals("method")) return true;
        if (!CORE_PROTOTYPES.containsKey(subName)) return true;
        // `try`, `catch`, `finally` are feature-gated.  When the `try`
        // feature is *off* they are not reserved and can participate in
        // indirect-object parsing (Error.pm's `catch CLASS with {...}` idiom).
        if (parser != null
                && (subName.equals("try") || subName.equals("catch") || subName.equals("finally"))
                && !parser.ctx.symbolTable.isFeatureCategoryEnabled("try")) {
            return true;
        }
        // Before feature 'isa' is enabled, a leading `isa Class(...)` is the
        // classic indirect-object spelling of `Class->isa(...)`, not the infix
        // class-membership operator.
        if (parser != null && subName.equals("isa")
                && !parser.ctx.symbolTable.isFeatureCategoryEnabled("isa")) {
            return true;
        }
        return false;
    }

    private static Node makeIndirectCall(Parser parser, Node invocant, String method,
                                         ListNode arguments, int tokenIndex, int methodIndex) {
        RuntimeScalar policyHint = HintHashRegistry.getCompileTimeHint("indirect/policy");
        String policy = policyHint == null ? "" : policyHint.toString();
        RuntimeScalar hook = HintHashRegistry.getCompileTimeHint("indirect/hook");
        if (policy.isEmpty()) {
            RuntimeScalar globalPolicy = GlobalVariable.getGlobalVariable("indirect::GLOBAL_POLICY");
            policy = globalPolicy == null ? "" : globalPolicy.toString();
            if (policy.equals("hook")) {
                hook = GlobalVariable.getGlobalVariable("indirect::GLOBAL_HOOK");
            }
        }
        if (!policy.isEmpty() && !policy.equals("off")) {
            var location = parser.ctx.errorUtil.getSourceLocationAccurate(methodIndex);
            String object;
            if (invocant instanceof IdentifierNode identifier) {
                object = identifier.name;
            } else if (invocant instanceof StringNode string) {
                object = string.value;
            } else {
                object = invocant.toString();
            }
            String message = "Indirect call of method \"" + method + "\" on object \"" + object
                    + "\" at " + location.fileName() + " line " + location.lineNumber();
            if (policy.equals("fatal")) {
                throw new PerlCompilerException(message + ".\n");
            }
            if (policy.equals("hook") && hook != null
                    && (hook.type == RuntimeScalarType.CODE
                    || (hook.type == RuntimeScalarType.REFERENCE
                    && hook.value instanceof RuntimeScalar ref
                    && ref.type == RuntimeScalarType.CODE))) {
                RuntimeArray hookArgs = new RuntimeArray();
                RuntimeArray.push(hookArgs, new RuntimeScalar(object));
                RuntimeArray.push(hookArgs, new RuntimeScalar(method));
                RuntimeArray.push(hookArgs, new RuntimeScalar(location.fileName()));
                RuntimeArray.push(hookArgs, new RuntimeScalar(location.lineNumber()));
                RuntimeCode.apply(hook, hookArgs, RuntimeContextType.VOID);
            }
            else if (policy.equals("warn")) {
                WarnDie.warn(new RuntimeScalar(message + "."),
                        new RuntimeScalar(""), location.fileName(), location.lineNumber());
            }
        }

        return new BinaryOperatorNode("->", invocant,
                new BinaryOperatorNode("(",
                        new OperatorNode("&", new IdentifierNode(method, methodIndex), methodIndex),
                        arguments, tokenIndex), tokenIndex);
    }

    private static Node parseIndirectMethodCall(Parser parser, IdentifierNode nameNode) {
        // If the subroutine does not exist and there are no parentheses, it is not a subroutine call

            /*  It can be a call to a subroutine that is not defined yet:

                `File::Path::rmtree` is a bareword (string) or a file handle

                    $ perl -e ' print File::Path::rmtree '
                    (no output)

                    $ perl -e ' print STDOUT File::Path::rmtree '
                    File::Path::rmtree

                `File::Path::rmtree $_` is a method call `$_->method`:

                    $ perl -e ' File::Path::rmtree $_ '
                    Can't call method "rmtree" on an undefined value at -e line 1.

                    $ perl -e ' File::Path::rmtree this '
                    Can't locate object method "rmtree" via package "File::Path" (perhaps you forgot to load "File::Path"?)
             */

        if (peek(parser).text.equals("$")) {
            ListNode arguments = consumeArgsWithPrototype(parser, "$");
            int index = parser.tokenIndex;

            // For indirect object syntax like "s2 $f", this should be treated as "$f->s2()"
            // not as "s2($f)". The first argument becomes the object.
            if (arguments.elements.size() > 0) {
                Node object = arguments.elements.get(0);
                // Create method call: object->method()
                return new BinaryOperatorNode("->", object, nameNode, index);
            }

            // Fallback to subroutine call if no arguments
            return new BinaryOperatorNode(
                    "(",
                    new OperatorNode("&", nameNode, index),
                    arguments,
                    index);
        }

        return nameNode;
    }

    public static Node parseSubroutineDefinition(Parser parser, boolean wantName, String declaration) {
        return parseSubroutineDefinition(parser, wantName, declaration, false);
    }

    public static Node parseSubroutineDefinition(
            Parser parser, boolean wantName, String declaration, boolean futureAsyncAwaitSub) {

        // my, our, state subs are handled in StatementResolver, not here
        if (declaration != null && (declaration.equals("my") || declaration.equals("state"))) {
            throw new PerlCompilerException("Internal error: my/state sub should be handled in StatementResolver");
        }

        // This method is responsible for parsing an anonymous subroutine (a subroutine without a name)
        // or a named subroutine based on the 'wantName' flag.
        int currentIndex = parser.tokenIndex;

        // Initialize the subroutine name to null. This will store the name of the subroutine if 'wantName' is true.
        String subName = null;

        // If the 'wantName' flag is true and the next token is an identifier (or starts with ' or ::), we parse the subroutine name.
        // Note: ' and :: can start a subroutine name (old-style package separator or explicit main:: prefix)
        if (wantName && (peek(parser).type == LexerTokenType.IDENTIFIER || peek(parser).text.equals("'") || peek(parser).text.equals("::"))) {
            // 'parseSubroutineIdentifier' is called to handle cases where the subroutine name might be complex
            // (e.g., namespaced, fully qualified names). It may return null if no valid name is found.
            subName = IdentifierParser.parseSubroutineIdentifier(parser);
            if (subName != null) {
                parser.parsedNamedSub = true;
            }

            if (subName == null && peek(parser).text.equals("'")
                    && !parser.ctx.symbolTable.isFeatureCategoryEnabled("apostrophe_as_package_separator")) {
                throwDisabledLeadingApostropheSubError(parser);
            }

            // Mark named subroutines as non-packages in packageExistsCache immediately
            // This helps indirect object detection distinguish subs from packages.
            // IMPORTANT: Use the fully qualified name so that `sub error` in Template::Base
            // doesn't prevent `error` from being used as a class name in indirect method
            // syntax from other packages (e.g., `parse error` in main should still work
            // as indirect method call `error->parse()`).
            if (subName != null && !subName.contains("::")) {
                String qualifiedSubName = parser.ctx.symbolTable.getCurrentPackage() + "::" + subName;
                GlobalVariable.packageExistsCache.putIfAbsent(qualifiedSubName, false);
            } else if (subName != null) {
                // A qualified declaration creates the enclosing package stash.
                // Besides matching Perl's symbol-table behavior, this lets a
                // later `method Package` distinguish Package from a bareword
                // argument even when the package was introduced only by
                // `sub Package::method { ... }`.
                int lastSeparator = subName.lastIndexOf("::");
                String declaringPackage = subName.substring(0, lastSeparator);
                if (!declaringPackage.isEmpty()) {
                    GlobalVariable.ensurePackageStash(declaringPackage);
                }
                GlobalVariable.packageExistsCache.putIfAbsent(subName, false);
            }
        }

        // Initialize the prototype node to null. This will store the prototype of the subroutine if it exists.
        String prototype = null;

        // Initialize a list to store any attributes the subroutine might have.
        List<String> attributes = new ArrayList<>();

        // Check for invalid prototype-like constructs without parentheses
        if (peek(parser).text.equals("<") || peek(parser).text.equals("__FILE__")) {
            // This looks like a prototype but without parentheses - it's invalid
            if (subName != null) {
                String fullName = NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
                parser.throwCleanError("Illegal declaration of subroutine " + fullName);
            } else {
                parser.throwCleanError("Illegal declaration of anonymous subroutine");
            }
        }

        // Build display name for attribute warnings
        String attrSubDisplayName;
        if (subName != null) {
            attrSubDisplayName = NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
        } else {
            attrSubDisplayName = parser.ctx.symbolTable.getCurrentPackage() + "::__ANON__";
        }

        // While there are attributes (denoted by a colon ':'), we keep parsing them.
        // Track prevAttrPrototype to detect ":prototype(X) : prototype(Y)" across colon-separated calls
        String prevAttrProto = null;
        while (peek(parser).text.equals(":")) {
            String attrPrototype = consumeAttributes(parser, attributes, null, attrSubDisplayName, prevAttrProto);
            if (attrPrototype != null) {
                prevAttrProto = attrPrototype; // remember for "discards earlier" warning in next call
                prototype = attrPrototype;
            }
        }

        ListNode signature = null;
        boolean signatureArgsWarningsEnabled = false;
        boolean previousParsingSignaturedSubroutine = parser.parsingSignaturedSubroutine;
        // Scope index for signature parameter variables (for strict vars checking).
        // Entered before parseSignature() so that default value expressions can
        // reference earlier parameters, and exited after the block body is parsed.
        int signatureScopeIndex = -1;

        // Check if the next token is an opening parenthesis '(' indicating a prototype.
        if (peek(parser).text.equals("(")) {
            // A required file may execute a BEGIN-time callback while this
            // compilation unit is still being parsed.  Those callbacks use a
            // transient symbol-table snapshot; its feature bits can be copied
            // back into the active parser scope even though the feature was
            // never enabled in this file.  In particular, that made ordinary
            // prototypes in a later do FILE load look like signatures after
            // test.pl's watchdog setup.  The Feature manager records actual
            // lexical imports, so require both sources of evidence here.
            boolean signaturesEnabled = parser.parsingFunctionParametersDeclaration
                    || parser.ctx.symbolTable.isFeatureCategoryEnabled("signatures")
                    && org.perlonjava.runtime.perlmodule.Feature.getFeatureManager()
                    .getEnabledFeatures().contains("signatures");
            if (signaturesEnabled) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Signatures feature enabled");
                // Enter a scope for signature parameter variables so the parse-time
                // strict vars check can find them.  SignatureParser.parseParameter()
                // registers each parameter directly in this scope.
                signatureScopeIndex = parser.ctx.symbolTable.enterScope();
                signatureArgsWarningsEnabled = parser.ctx.symbolTable
                        .isWarningCategoryEnabled("experimental::args_array_with_signatures");
                // If the signatures feature is enabled, we parse a signature.
                signature = parseSignature(parser, subName);
                parser.parsingSignaturedSubroutine = true;
                if (peek(parser).text.equals(":")) {
                    if (!parser.parsingFunctionParametersDeclaration) {
                        parser.throwError("Subroutine attributes must come before the signature");
                    }
                    while (peek(parser).text.equals(":")) {
                        String attrPrototype = consumeAttributes(
                                parser, attributes, prototype, attrSubDisplayName, prevAttrProto);
                        if (attrPrototype != null) {
                            prevAttrProto = attrPrototype;
                            prototype = attrPrototype;
                        }
                    }
                }
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Signature AST: " + signature);
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("next token " + peek(parser));
            } else {
                // If the signatures feature is not enabled, we just parse the prototype as a string.
                // If a prototype exists, we parse it using 'parseRawString' method which handles it like the 'q()' operator.
                // This means it will take everything inside the parentheses as a literal string.
                int prototypeStartIndex = parser.tokenIndex;
                try {
                    prototype = ((StringNode) StringParser.parseRawString(parser, "q")).value;
                } catch (PerlCompilerException e) {
                    if (e.getMessage() != null && e.getMessage().contains("Can't find string terminator")) {
                        var location = parser.ctx.errorUtil.getSourceLocationAccurate(prototypeStartIndex);
                        throw new PerlParserException("Prototype not terminated at " + location.fileName()
                                + " line " + location.lineNumber() + ".\n");
                    }
                    throw e;
                }

                // Validate prototype - certain characters are not allowed
                if (prototype.contains("<>") || prototype.contains("__FILE__")) {
                    if (subName != null) {
                        String fullName = NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
                        parser.throwCleanError("Illegal declaration of subroutine " + fullName);
                    } else {
                        parser.throwCleanError("Illegal declaration of anonymous subroutine");
                    }
                }

                // Emit "Illegal character in prototype" warning for (proto) syntax
                // For (proto) syntax, Perl uses "?" as the name for anonymous subs
                {
                    String protoDisplayName;
                    if (subName != null) {
                        protoDisplayName = NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
                    } else {
                        protoDisplayName = "?";
                    }
                    emitIllegalProtoWarning(parser, prototype, protoDisplayName);
                }

                // Build display name for :prototype() warnings
                // For :prototype(), Perl uses the full qualified name or __ANON__
                String subDisplayName;
                if (subName != null) {
                    subDisplayName = NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
                } else {
                    subDisplayName = parser.ctx.symbolTable.getCurrentPackage() + "::__ANON__";
                }

                // While there are attributes after the prototype (denoted by a colon ':'), we keep parsing them.
                while (peek(parser).text.equals(":")) {
                    String attrPrototype = consumeAttributes(parser, attributes, prototype, subDisplayName);
                    if (attrPrototype != null) {
                        prototype = attrPrototype;
                    }
                }
                if (attributes.contains("method") && prototype != null && prototype.contains("$")) {
                    parser.throwError("syntax error");
                }
            }
        }

        // Ensure attributes.pm is loaded after parsing both pre-signature and
        // Function::Parameters post-signature attributes.
        if (parser.parsingFunctionParametersDeclaration
                && !parser.functionParametersAttributes.isEmpty()) {
            for (int i = parser.functionParametersAttributes.size() - 1; i >= 0; i--) {
                String configuredAttribute = parser.functionParametersAttributes.get(i);
                if (configuredAttribute.startsWith("prototype(")
                        && configuredAttribute.endsWith(")")) {
                    prototype = configuredAttribute.substring(
                            "prototype(".length(), configuredAttribute.length() - 1);
                }
                if (!attributes.contains(configuredAttribute)) {
                    attributes.add(0, configuredAttribute);
                }
            }
        }
        if (!attributes.isEmpty()) {
            org.perlonjava.runtime.operators.ModuleOperators.require(new RuntimeScalar("attributes.pm"));
        }
        if (subName != null && attributes.contains("const")) {
            parser.throwError(":const is not permitted on named subroutines");
        }
        if (futureAsyncAwaitSub && attributes.contains("lvalue")) {
            String location = parser.ctx.errorUtil == null
                    ? ""
                    : parser.ctx.errorUtil.warningLocation(currentIndex);
            org.perlonjava.runtime.operators.WarnDie.warn(
                    new RuntimeScalar("The :lvalue attribute has no effect on an async sub"
                            + location + ".\n"),
                    new RuntimeScalar("misc"));
        }

        if (wantName && subName != null && !peek(parser).text.equals("{")) {
            // A named subroutine can be predeclared without a block of code.
            String fullName = NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
            RuntimeScalar codeRefScalar = GlobalVariable.defineGlobalCodeRef(fullName);
            RuntimeCode codeRef = (RuntimeCode) codeRefScalar.value;
            // Mark as explicitly declared so *{glob}{CODE} returns this code ref
            codeRef.isDeclared = true;

            // Only set prototype/attributes on a forward declaration if the sub
            // doesn't already have a body. Perl 5 ignores prototype changes from
            // forward redeclarations of already-defined subs.
            boolean hasBody = codeRef.subroutine != null || codeRef.methodHandle != null
                    || codeRef.compilerSupplier != null
                    || codeRef.constantValue != null;
            if (!hasBody) {
                codeRef.prototype = prototype;
                codeRef.attributes = attributes;
            } else {
                // A declaration after a body cannot retroactively turn that
                // body into an lvalue CV.  Keep processing any other
                // attributes (including user handlers) in source order.
                if (!codeRef.isStatic && attributes != null && attributes.contains("lvalue")) {
                    String location = "";
                    if (parser.ctx.errorUtil != null) {
                        int line = parser.ctx.errorUtil.getLineNumber(currentIndex);
                        location = " at " + parser.ctx.compilerOptions.fileName + " line " + line + ".\n";
                    }
                    org.perlonjava.runtime.operators.WarnDie.warn(
                            new RuntimeScalar("lvalue attribute ignored after the subroutine has been defined" + location),
                            new RuntimeScalar(""));
                    attributes = new java.util.ArrayList<>(attributes);
                    attributes.remove("lvalue");
                }
                // When redeclaring an existing sub with attributes (e.g., sub X : method),
                // merge the new attributes into the existing ones. This matches Perl's behavior
                // where `sub X { ... } sub X : method` adds the method attribute to X.
                if (attributes != null && !attributes.isEmpty()) {
                    if (codeRef.attributes == null) {
                        codeRef.attributes = new java.util.ArrayList<>(attributes);
                    } else {
                        for (String attr : attributes) {
                            if (!codeRef.attributes.contains(attr)) {
                                codeRef.attributes.add(attr);
                            }
                        }
                    }
                }

                // Emit "Prototype mismatch" warning when redeclaring with different prototype
                String oldProto = codeRef.prototype;
                if (prototype != null || oldProto != null) {
                    String oldDisplay = oldProto == null ? ": none" : " (" + oldProto + ")";
                    String newDisplay = prototype == null ? "none" : "(" + prototype + ")";
                    if (!prototypesMatch(oldProto, prototype)) {
                        String location = "";
                        if (parser.ctx.errorUtil != null) {
                            int line = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex);
                            location = " at " + parser.ctx.compilerOptions.fileName + " line " + line + ".\n";
                        }
                        String msg = "Prototype mismatch: sub " + fullName + oldDisplay + " vs " + newDisplay + location;
                        org.perlonjava.runtime.operators.WarnDie.warn(
                                new RuntimeScalar(msg), new RuntimeScalar(""));
                    }
                }
            }

            // Validate attributes on forward declarations too
            if (attributes != null && !attributes.isEmpty()) {
                String packageToUse = parser.ctx.symbolTable.getCurrentPackage();
                // For cross-package declarations like "sub Y::bar : foo", use the
                // original CV's package (where the code was first compiled), not
                // the syntactic target package. This matches Perl 5 behavior.
                if (codeRef.packageName != null) {
                    packageToUse = codeRef.packageName;
                } else if (subName.contains("::")) {
                    packageToUse = subName.substring(0, subName.lastIndexOf("::"));
                }
                callModifyCodeAttributes(packageToUse, codeRefScalar, attributes, parser, currentIndex);
            }

            ListNode result = new ListNode(parser.tokenIndex);
            result.setAnnotation("compileTimeOnly", true);
            if (futureAsyncAwaitSub) {
                result.setAnnotation("futureAsyncAwaitSub", true);
            }
            return result;
        }

        if (!wantName && !peek(parser).text.equals("{")) {
            if (parser.parsingFunctionParametersDeclaration) {
                String keyword = parser.functionParametersKeyword == null
                        ? "fun" : parser.functionParametersKeyword;
                parser.throwError("In " + keyword
                        + " (anon): I was expecting a function body, not \""
                        + peek(parser).text + "\"");
            }
            parser.throwCleanError("Illegal declaration of anonymous subroutine");
        }

        // After parsing name, prototype, and attributes, we expect an opening curly brace '{' to denote the start of the subroutine block.
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");

        if (subName != null && prototype != null) {
            String headerName = NameNormalizer.normalizeVariableName(
                    subName, parser.ctx.symbolTable.getCurrentPackage());
            parser.declaredSubPrototypes.put(headerName, prototype);
            if (parser.parsingFunctionParametersDeclaration) {
                parser.functionParametersDeclaredPrototypes.add(headerName);
            } else {
                parser.functionParametersDeclaredPrototypes.remove(headerName);
            }
        }

        // Save the current subroutine context and set the new one
        String previousSubroutine = parser.ctx.symbolTable.getCurrentSubroutine();
        boolean previousInSubroutineBody = parser.ctx.symbolTable.isInSubroutineBody();
        boolean previousFutureAsyncAwaitSub = parser.parsingFutureAsyncAwaitSub;
        String previousForbiddenContext = parser.futureAsyncAwaitForbiddenContext;

        // Set the current subroutine name (use empty string for anonymous subs)
        // Use fully qualified name so ByteCodeSourceMapper records the declaration-time
        // package, not whatever package might be set inside the sub body
        String qualifiedSubName = subName != null
                ? NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage())
                : "";
        if (subName != null) {
            parser.compilingSubroutineBodies.push(qualifiedSubName);
        }
        parser.ctx.symbolTable.setCurrentSubroutine(qualifiedSubName);
        // We are now parsing inside a subroutine body (named or anonymous)
        parser.ctx.symbolTable.setInSubroutineBody(true);
        parser.parsingFutureAsyncAwaitSub = futureAsyncAwaitSub;
        // A nested subroutine runs outside the enclosing expression or loop.
        parser.futureAsyncAwaitForbiddenContext = null;
        Parser.LexicalSubWarningFrame lexicalSubWarningFrame =
                new Parser.LexicalSubWarningFrame(subName == null);
        parser.lexicalSubWarningFrames().push(lexicalSubWarningFrame);
        lexicalSubFrameStartVarIndex.put(
                lexicalSubWarningFrame,
                parser.ctx.symbolTable.getTopScopeNextIndex());
        java.util.BitSet definitionWarningFlags =
                (java.util.BitSet) parser.ctx.symbolTable.warningFlagsStack.peek().clone();
        java.util.BitSet definitionWarningFatalFlags =
                (java.util.BitSet) parser.ctx.symbolTable.warningFatalStack.peek().clone();
        java.util.BitSet definitionWarningDisabledFlags =
                (java.util.BitSet) parser.ctx.symbolTable.warningDisabledStack.peek().clone();
        String definitionWarningBits = parser.ctx.symbolTable.getWarningBitsString();
        java.util.Set<String> definitionDisabledWarningCategories =
                new java.util.LinkedHashSet<>(
                        parser.ctx.symbolTable.getDisabledWarningCategories());
        int definitionFeatureFlags = parser.ctx.symbolTable.featureFlagsStack.peek();
        int definitionStrictOptions = SpecialBlockParser.runtimeStrictOptions(
                parser.ctx.symbolTable, parser.parsingEvalString);

        int definitionAutovivificationHintId = HintHashRegistry.snapshotAutovivificationHintHash();

        try {
            // A subroutine body is a lexical pragma scope. ParseBlock manages
            // the symbol-table scope, while %^H needs its own matching scope so
            // pragmas such as bigfloat do not affect literals after the sub.
            HintHashRegistry.enterScope();
            BlockNode block;
            int sourceEndTokenIndex;
            int sourceFinalBodyTokenIndex;
            try {
                // Parse the block of the subroutine, which contains the actual code.
                block = ParseBlock.parseBlock(parser);

                // After the block, we expect a closing curly brace '}' to denote the end of the subroutine.
                // Check if we reached EOF instead of finding the closing brace
                if (parser.tokenIndex >= parser.tokens.size() ||
                        parser.tokens.get(parser.tokenIndex).type == LexerTokenType.EOF) {
                    parser.throwMissingRightCurlyOrSquareBracketError();
                }
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                sourceEndTokenIndex = parser.tokenIndex;
                sourceFinalBodyTokenIndex = lastBodyTokenIndex(
                        parser.tokens, block, sourceEndTokenIndex - 1);
            } finally {
                HintHashRegistry.exitScope();
            }
            List<PendingLexicalSubInit> pendingInits = pendingLexicalSubInits.remove(lexicalSubWarningFrame);
            if (pendingInits != null) {
                for (PendingLexicalSubInit pending : pendingInits) {
                    if (!insertAfterDeclaration(block.elements, pending.declaration(), pending.assignment())) {
                        block.elements.add(0, pending.assignment());
                    }
                }
            }
            if (definitionAutovivificationHintId != 0) {
                CompilerFlagNode definitionHints = StatementParser.callbackDefinitionFlags(
                        parser, definitionAutovivificationHintId);
                if (definitionHints != null) block.elements.add(0, definitionHints);
            }
            if (signature != null) {
                boolean previousSignatureWarningState = parser.signatureArgsWarningsEnabled;
                parser.signatureArgsWarningsEnabled = signatureArgsWarningsEnabled;
                Object defaults = signature.getAnnotation("signatureDefaultValueNodes");
                if (defaults instanceof List<?> nodes) {
                    for (Object defaultNode : nodes) {
                        if (defaultNode instanceof OperatorNode op
                                && ("shift".equals(op.operator) || "pop".equals(op.operator))) {
                            emitSignatureArgsWarning(parser, op.operator, op.getIndex(), true);
                        } else if (defaultNode instanceof Node node) {
                            warnForSignatureArgs(parser, node);
                        }
                    }
                }
                warnForSignatureArgs(parser, block);
                parser.signatureArgsWarningsEnabled = previousSignatureWarningState;
            }
            if (futureAsyncAwaitSub) {
                block.setAnnotation("futureAsyncAwaitSub", true);
                FutureAsyncAwaitParser.markFutureClass(block);
            }
            block.setAnnotation("definitionWarningFlags", definitionWarningFlags);
            block.setAnnotation("definitionWarningFatalFlags", definitionWarningFatalFlags);
            block.setAnnotation("definitionWarningDisabledFlags", definitionWarningDisabledFlags);
            block.setAnnotation(
                    "definitionDisabledWarningCategories",
                    definitionDisabledWarningCategories);
            block.setAnnotation("definitionFeatureFlags", definitionFeatureFlags);
            block.setAnnotation("definitionStrictOptions", definitionStrictOptions);
            if (lexicalSubWarningFrame.warning != null) {
                block.setAnnotation("deferredClosureWarning", lexicalSubWarningFrame.warning);
                block.setAnnotation("deferredClosureWarningLocation",
                        lexicalSubWarningFrame.location);
            }

            block.setAnnotation("subroutineSourceEndTokenIndex", sourceEndTokenIndex);

            // Insert signature code in the block
            if (signature != null) {
                block.setAnnotation("signatureMinArgs",
                        signature.getAnnotation("signatureMinArgs"));
                block.setAnnotation("signatureMaxArgs",
                        signature.getAnnotation("signatureMaxArgs"));
                block.setAnnotation("signatureSubName",
                        signature.getAnnotation("signatureSubName"));
                block.setAnnotation("signatureNamedParams",
                        signature.getAnnotation("signatureNamedParams"));
                block.setAnnotation("signatureRequiredNamedParams",
                        signature.getAnnotation("signatureRequiredNamedParams"));
                block.setAnnotation("signaturePositionalCount",
                        signature.getAnnotation("signaturePositionalCount"));
                block.setAnnotation("signatureInvocants",
                        signature.getAnnotation("signatureInvocants"));
                block.setAnnotation("signatureKeyword",
                        signature.getAnnotation("signatureKeyword"));
                block.setAnnotation("signaturePositionalRequired",
                        signature.getAnnotation("signaturePositionalRequired"));
                block.setAnnotation("signaturePositionalOptional",
                        signature.getAnnotation("signaturePositionalOptional"));
                block.setAnnotation("signatureNamedRequired",
                        signature.getAnnotation("signatureNamedRequired"));
                block.setAnnotation("signatureNamedOptional",
                        signature.getAnnotation("signatureNamedOptional"));
                block.setAnnotation("signatureParameterTypes",
                        signature.getAnnotation("signatureParameterTypes"));
                block.setAnnotation("signatureParameterTypeObjects",
                        signature.getAnnotation("signatureParameterTypeObjects"));
                block.setAnnotation("signatureParameterTypeObjectVariables",
                        signature.getAnnotation("signatureParameterTypeObjectVariables"));
                block.setAnnotation("signatureSlurpySigil",
                        signature.getAnnotation("signatureSlurpySigil"));
                block.setAnnotation("signatureSlurpyName",
                        signature.getAnnotation("signatureSlurpyName"));
                block.elements.addAll(0, signature.elements);
            }

            if (subName == null) {
                Node result = handleAnonSub(parser, subName, prototype, attributes, block, currentIndex,
                        sourceEndTokenIndex, sourceFinalBodyTokenIndex);
                if (futureAsyncAwaitSub && result instanceof AbstractNode abstractNode) {
                    abstractNode.setAnnotation("futureAsyncAwaitSub", true);
                }
                return result;
            } else if (parser.parsingFunctionParametersDeclaration
                    && (parser.functionParametersRuntime
                    || parser.functionParametersInstallSub != null
                    || parser.functionParametersInstallSubCallback != null)) {
                String fullName = NameNormalizer.normalizeVariableName(
                        subName, parser.ctx.symbolTable.getCurrentPackage());
                SubroutineNode runtimeCode = handleAnonSub(
                        parser, null, prototype, attributes, block, currentIndex,
                        sourceEndTokenIndex, sourceFinalBodyTokenIndex);
                runtimeCode.setAnnotation("functionParametersRuntimeName", fullName);
                if (parser.functionParametersInstallSub != null) {
                    Node installer = new OperatorNode("&",
                            new IdentifierNode(parser.functionParametersInstallSub, currentIndex),
                            currentIndex);
                    ListNode installerArguments = new ListNode(List.of(
                            new StringNode(subName, currentIndex), runtimeCode), currentIndex);
                    return new BinaryOperatorNode("(", installer, installerArguments, currentIndex);
                }
                if (parser.functionParametersInstallSubCallback != null) {
                    long callbackId = FUNCTION_PARAMETERS_INSTALLER_SEQUENCE.incrementAndGet();
                    String callbackName = "Function::Parameters::Internal::__install_callback_" + callbackId;
                    GlobalVariable.globalVariables.put(callbackName,
                            parser.functionParametersInstallSubCallback);
                    Node installer = new OperatorNode("$",
                            new IdentifierNode(callbackName, currentIndex), currentIndex);
                    ListNode installerArguments = new ListNode(List.of(
                            new StringNode(subName, currentIndex), runtimeCode), currentIndex);
                    return new BinaryOperatorNode("(", installer, installerArguments, currentIndex);
                }
                OperatorNode glob = new OperatorNode("*",
                        new IdentifierNode(fullName, currentIndex), currentIndex);
                glob.setAnnotation("explicitGlobDereference", true);
                return new BinaryOperatorNode("=", glob, runtimeCode, currentIndex);
            } else {
                return handleNamedSub(
                        parser, subName, prototype, attributes, block, declaration, currentIndex);
            }
        } finally {
            // Exit the signature scope if we entered one
            if (signatureScopeIndex >= 0) {
                parser.ctx.symbolTable.exitScope(signatureScopeIndex);
            }
            // Restore the previous subroutine context
            parser.ctx.symbolTable.setCurrentSubroutine(previousSubroutine);
            parser.ctx.symbolTable.setInSubroutineBody(previousInSubroutineBody);
            parser.parsingFutureAsyncAwaitSub = previousFutureAsyncAwaitSub;
            parser.futureAsyncAwaitForbiddenContext = previousForbiddenContext;
            parser.parsingSignaturedSubroutine = previousParsingSignaturedSubroutine;
            parser.lexicalSubWarningFrames().remove(lexicalSubWarningFrame);
            lexicalSubFrameStartVarIndex.remove(lexicalSubWarningFrame);
            pendingLexicalSubInits.remove(lexicalSubWarningFrame);
            if (subName != null) {
                parser.compilingSubroutineBodies.pop();
            }
        }
    }

    /** Emit Perl's compile-time experimental warnings for uses of {@code @_}.
     * Nested ordinary anonymous subs have their own signature context and are
     * deliberately not traversed here. */
    private static void warnForSignatureArgs(Parser parser, Node node) {
        warnForSignatureArgs(parser, node, null);
    }

    private static void warnForSignatureArgs(Parser parser, Node node, String parentOperator) {
        if (node == null || node instanceof SubroutineNode) return;
        if (node instanceof StringNode source && "eval".equals(parentOperator)
                && source.value.contains("$_[")) {
            emitSignatureArgsWarning(parser, "array element", node.getIndex());
            return;
        }
        if (node instanceof OperatorNode op) {
            if ("@".equals(op.operator) && op.operand instanceof IdentifierNode id
                    && "_".equals(id.name)) {
                String operation = switch (parentOperator == null ? "" : parentOperator) {
                    case "shift" -> "shift";
                    case "pop" -> "pop";
                    case "[", "{" -> "array element";
                    case "push" -> "push";
                    case "unshift" -> "unshift";
                    case "splice" -> "splice";
                    case "keys" -> "keys on array";
                    case "values" -> "values on array";
                    case "each" -> "each on array";
                    case "print" -> "print";
                    default -> parentOperator == null ? "line sequence" : "subroutine entry";
                };
                emitSignatureArgsWarning(parser, operation, node.getIndex());
                return;
            }
            if ("$".equals(op.operator) && op.operand instanceof IdentifierNode id
                    && "_".equals(id.name) && "[".equals(parentOperator)) {
                emitSignatureArgsWarning(parser, "array element", node.getIndex());
                return;
            }
            if (("shift".equals(op.operator) || "pop".equals(op.operator))
                    && op.operand == null) {
                emitSignatureArgsWarning(parser, op.operator, node.getIndex(), true);
            }
            if ("goto".equals(op.operator)) {
                emitSignatureArgsWarning(parser, "goto", node.getIndex());
            }
            warnForSignatureArgs(parser, op.operand, op.operator);
            return;
        }
        if (node instanceof BinaryOperatorNode binary) {
            if ("(".equals(binary.operator)
                    && binary.getBooleanAnnotation("shareCallerArgs")) {
                emitSignatureArgsWarning(parser, "subroutine entry", binary.getIndex(), true);
                return;
            }
            warnForSignatureArgs(parser, binary.left, binary.operator);
            warnForSignatureArgs(parser, binary.right, binary.operator);
            return;
        }
        if (node instanceof TernaryOperatorNode ternary) {
            warnForSignatureArgs(parser, ternary.condition, ternary.operator);
            warnForSignatureArgs(parser, ternary.trueExpr, ternary.operator);
            warnForSignatureArgs(parser, ternary.falseExpr, ternary.operator);
            return;
        }
        if (node instanceof ListNode list) {
            for (Node element : list.elements) warnForSignatureArgs(parser, element, parentOperator);
            return;
        }
        if (node instanceof BlockNode block) {
            for (Node element : block.elements) warnForSignatureArgs(parser, element, parentOperator);
            return;
        }
        if (node instanceof HashLiteralNode hash) {
            for (Node element : hash.elements) warnForSignatureArgs(parser, element, parentOperator);
            return;
        }
        if (node instanceof ArrayLiteralNode array) {
            for (Node element : array.elements) warnForSignatureArgs(parser, element, parentOperator);
        }
    }

    private static void emitSignatureArgsWarning(Parser parser, String operation, int tokenIndex) {
        emitSignatureArgsWarning(parser, operation, tokenIndex, false);
    }

    private static void emitSignatureArgsWarning(Parser parser, String operation, int tokenIndex,
                                                 boolean implicit) {
        if (!parser.signatureArgsWarningsEnabled) return;
        String message = (implicit ? "Implicit use of @_ in " : "Use of @_ in ") + operation
                + " with signatured subroutine is experimental";
        String location = parser.ctx.errorUtil.warningLocation(tokenIndex);
        org.perlonjava.runtime.operators.WarnDie.warn(
                new RuntimeScalar(message), new RuntimeScalar(location));
    }

    static String consumeAttributes(Parser parser, List<String> attributes) {
        return consumeAttributes(parser, attributes, null, null, null);
    }

    /**
     * Parse attributes after a colon. Returns a prototype string if :prototype(...) is found.
     *
     * @param parser     The parser
     * @param attributes List to accumulate parsed attribute strings
     * @param priorPrototype The prototype set by (proto) syntax, for "overridden" warning (may be null)
     * @param subDisplayName The sub name for warning messages (may be null for anon subs)
     * @return The prototype string from :prototype(...), or null if not found
     */
    static String consumeAttributes(Parser parser, List<String> attributes, String priorPrototype, String subDisplayName) {
        return consumeAttributes(parser, attributes, priorPrototype, subDisplayName, null);
    }

    /**
     * Parse attributes after a colon. Returns a prototype string if :prototype(...) is found.
     *
     * @param parser     The parser
     * @param attributes List to accumulate parsed attribute strings
     * @param parenPrototype The prototype from (proto) syntax, for "overridden" warning (may be null)
     * @param subDisplayName The sub name for warning messages (may be null for anon subs)
     * @param prevAttrPrototype Prototype from a previous :prototype(...) call, for "discards" warning (may be null)
     * @return The prototype string from :prototype(...), or null if not found
     */
    static String consumeAttributes(Parser parser, List<String> attributes, String parenPrototype,
                                     String subDisplayName, String prevAttrPrototype) {
        // Consume the colon
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ":");

        if (parser.tokens.get(parser.tokenIndex).text.equals("=")) {
            parser.throwError("Use of := for an empty attribute list is not allowed");
        }
        if (peek(parser).text.equals("=")) {
            return null;
        }

        String prototype = null;

        // Loop to handle space-separated attributes after a single colon
        // e.g., `: locked method` parses both `locked` and `method`
        while (peek(parser).type == LexerTokenType.IDENTIFIER) {
            String attrString = TokenUtils.consume(parser, LexerTokenType.IDENTIFIER).text;
            if (parser.tokens.get(parser.tokenIndex).text.equals("(")) {
                String argString;
                try {
                    // Parse the parenthesized parameter using raw string parsing.
                    // Unlike q(), Perl's attribute parameter parsing preserves backslashes:
                    // :Foo(\() gives parameter \( not ( — backslash is kept literally.
                    StringParser.ParsedString rawStr = StringParser.parseRawStrings(
                            parser, parser.ctx, parser.tokens, parser.tokenIndex, 1);
                    parser.tokenIndex = rawStr.next;
                    argString = rawStr.buffers.getFirst();
                } catch (PerlCompilerException e) {
                    // Rethrow with Perl-compatible message for unterminated parens
                    if (e.getMessage() != null && e.getMessage().contains("Can't find string terminator")) {
                        String loc = parser.ctx.errorUtil.warningLocation(parser.tokenIndex);
                        throw new PerlCompilerException(
                                "Unterminated attribute parameter in attribute list" + loc + ".\n");
                    }
                    throw e;
                }

                if (attrString.equals("prototype")) {
                    //  :prototype($)
                    // Validate prototype characters first (Perl emits this before "overridden")
                    emitIllegalProtoWarning(parser, argString, subDisplayName);
                    // Emit "Prototype overridden" warning if prior prototype was set from (proto) syntax
                    if (parenPrototype != null && subDisplayName != null) {
                        String msg = "Prototype '" + parenPrototype + "' overridden by attribute 'prototype("
                                + argString + ")' in " + subDisplayName;
                        String loc = parser.ctx.errorUtil.warningLocation(parser.tokenIndex);
                        org.perlonjava.runtime.operators.WarnDie.warn(
                                new RuntimeScalar(msg), new RuntimeScalar(loc));
                    }
                    // Emit "discards earlier prototype" warning if :prototype was already set
                    // (either in this same call or from a previous :prototype() call)
                    String existingAttrProto = prototype != null ? prototype : prevAttrPrototype;
                    if (existingAttrProto != null && subDisplayName != null) {
                        if (parser.parsingFunctionParametersDeclaration) {
                            parser.throwCleanError("Can't redefine prototype");
                        }
                        String msg = "Attribute prototype(" + argString
                                + ") discards earlier prototype attribute in same sub";
                        String loc = parser.ctx.errorUtil.warningLocation(parser.tokenIndex);
                        org.perlonjava.runtime.operators.WarnDie.warn(
                                new RuntimeScalar(msg), new RuntimeScalar(loc));
                    }
                    prototype = argString;
                }

                attrString += "(" + argString + ")";
            }

            // Consume the attribute name (an identifier) and add it to the attributes list.
            attributes.add(attrString);
        }

        // Check for invalid separator characters after attributes
        // Valid separators are: colon (:), semicolon (;), opening/closing brace ({, }), assignment (=), EOF
        if (!attributes.isEmpty()) {
            LexerToken nextToken = peek(parser);
            if (nextToken.type == LexerTokenType.OPERATOR) {
                String t = nextToken.text;
                if (!t.equals(":") && !t.equals(";") && !t.equals("{") && !t.equals("}") && !t.equals("=")
                        && !t.equals("(") && !t.equals(",") && !t.equals(")")
                        && !t.equals("$") && !t.equals("@") && !t.equals("%")) {
                    // Check for :: (double colon is invalid separator in attr list)
                    if (t.equals("::") || (t.length() == 1 && !Character.isWhitespace(t.charAt(0)))) {
                        throw new PerlCompilerException(parser.tokenIndex,
                                "Invalid separator character '" + t.charAt(0) + "' in attribute list",
                                parser.ctx.errorUtil);
                    }
                }
            }
        }

        return prototype;
    }

    public static ListNode handleNamedSub(
            Parser parser, String subName, String prototype, List<String> attributes,
            BlockNode block, String declaration, int declarationTokenIndex) {
        return handleNamedSubWithFilter(
                parser, subName, prototype, attributes, block, false, declaration,
                declarationTokenIndex);
    }

    static boolean isConstantCvBody(String prototype, Node block) {
        if (prototype == null || (!prototype.isEmpty() && !"()".equals(prototype)) || block == null) {
            return false;
        }
        List<Node> elements;
        if (block instanceof BlockNode blockNode) {
            elements = blockNode.elements;
        } else if (block instanceof ListNode listNode) {
            elements = listNode.elements;
        } else {
            elements = List.of(block);
        }
        if (elements.isEmpty() || elements.size() > 2) {
            return false;
        }
        Node node = elements.getLast();
        if (elements.size() == 2 && !(elements.getFirst() instanceof NumberNode number
                && number.value.equals("0"))) {
            return false;
        }
        while (node instanceof ListNode list && list.handle == null && list.elements.size() == 1) {
            node = list.elements.get(0);
        }
        return node instanceof NumberNode || node instanceof StringNode;
    }

    /**
     * Recognizes the narrow lexical-read form that may be frozen as a
     * constant CV.  A lexical sub returning a literal is still a fresh-CV
     * closure and must not share the scalar returned by separate calls.
     */
    static boolean isSimpleLexicalConstantBody(Parser parser, String prototype, Node block) {
        if (prototype == null || (!prototype.isEmpty() && !"()".equals(prototype))
                || block == null) {
            return false;
        }
        List<Node> elements;
        if (block instanceof BlockNode blockNode) {
            elements = blockNode.elements;
        } else if (block instanceof ListNode listNode) {
            elements = listNode.elements;
        } else {
            elements = List.of(block);
        }
        if (elements.isEmpty() || elements.size() > 2) {
            return false;
        }
        Node body = elements.getLast();
        if (elements.size() == 2 && !(elements.getFirst() instanceof NumberNode number
                && number.value.equals("0"))) {
            return false;
        }
        while (body instanceof ListNode list && list.handle == null && list.elements.size() == 1) {
            body = list.elements.get(0);
        }
        IdentifierNode identifier = body instanceof IdentifierNode id ? id
                : body instanceof OperatorNode op && "$".equals(op.operator)
                        && op.operand instanceof IdentifierNode id ? id : null;
        return identifier != null && isLexicalVariable(parser, identifier.name);
    }

    private static boolean isLexicalVariable(Parser parser, String name) {
        for (String candidate : List.of(name, "$" + name)) {
            SymbolTable.SymbolEntry entry = parser.ctx.symbolTable.getSymbolEntry(candidate);
            if (entry != null && ("my".equals(entry.decl()) || "state".equals(entry.decl()))) {
                return true;
            }
        }
        return false;
    }

    public static ListNode handleNamedSubWithFilter(
            Parser parser, String subName, String prototype, List<String> attributes,
            BlockNode block, boolean filterLexicalMethods, String declaration) {
        return handleNamedSubWithFilter(
                parser, subName, prototype, attributes, block, filterLexicalMethods,
                declaration, parser.tokenIndex);
    }

    private static ListNode handleNamedSubWithFilter(
            Parser parser, String subName, String prototype, List<String> attributes,
            BlockNode block, boolean filterLexicalMethods, String declaration,
            int declarationTokenIndex) {
        // `sub BEGIN { ... }` / `sub END { ... }` / etc.: phaser-named subs
        // are treated like the corresponding `BEGIN { ... }` block — the body
        // runs at compile time. This is what real perl does and what idioms
        // like the upstream Storable test suite rely on
        // (`sub BEGIN { unshift @INC, 't/lib' }`).
        //
        // We deliberately do NOT also install Pkg::BEGIN as a callable sub;
        // perl does, but explicitly invoking BEGIN/END/etc. as a regular sub
        // is vanishingly rare, and `runSpecialBlock` mutates the block AST
        // (prepends `local ${^GLOBAL_PHASE}`), so re-using the same node for
        // the global definition would be unsafe.
        if (subName != null && block != null) {
            switch (subName) {
                case "BEGIN":
                case "END":
                case "CHECK":
                case "INIT":
                case "UNITCHECK":
                    if (prototype != null) {
                        WarnDie.warn(
                                new RuntimeScalar("Prototype on " + subName + " block ignored"),
                                new RuntimeScalar(parser.ctx.errorUtil.warningLocation(block.tokenIndex)));
                    }
                    if (attributes != null && !attributes.isEmpty()) {
                        WarnDie.warn(
                                new RuntimeScalar("Attribute on " + subName + " block ignored"),
                                new RuntimeScalar(parser.ctx.errorUtil.warningLocation(block.tokenIndex)));
                    }
                    SpecialBlockParser.runSpecialBlock(parser, subName, block);
                    ListNode noop = new ListNode(parser.tokenIndex);
                    noop.setAnnotation("compileTimeOnly", true);
                    return noop;
                default:
                    break;
            }
        }

        // Check if there's a lexical forward declaration (our/my/state sub name;) that this definition should fulfill
        String lexicalKey = "&" + subName;
        SymbolTable.SymbolEntry lexicalEntry = parser.ctx.symbolTable.getSymbolEntry(lexicalKey);
        String packageToUse = parser.ctx.symbolTable.getCurrentPackage();

        // If the package stash has been aliased (e.g. via `*{Pkg::} = *{Other::}`), then
        // new symbols defined in this package should land in the effective stash.
        packageToUse = GlobalVariable.resolveStashAlias(packageToUse);

        if (lexicalEntry != null && lexicalEntry.ast() instanceof OperatorNode varNode) {
            // Check if this is an "our sub" forward declaration
            Boolean isOurSub = (Boolean) varNode.getAnnotation("isOurSub");
            if (isOurSub != null && isOurSub) {
                // Use the package from the forward declaration, not the current package
                String storedFullName = (String) varNode.getAnnotation("fullSubName");
                if (storedFullName != null && storedFullName.contains("::")) {
                    // Extract package from stored full name (e.g., "main::d" -> "main")
                    int lastColon = storedFullName.lastIndexOf("::");
                    packageToUse = storedFullName.substring(0, lastColon);
                }
            } else if (lexicalEntry.decl().equals("my") || lexicalEntry.decl().equals("state")) {
                // This is a "my sub" or "state sub" forward declaration
                // The body should be filled in by creating a runtime code object
                String hiddenVarName = (String) varNode.getAnnotation("hiddenVarName");
                if (hiddenVarName != null) {
                    boolean runtimeLexicalSub = varNode.getBooleanAnnotation("runtimeLexicalSub");
                    if (runtimeLexicalSub
                            && varNode.getAnnotation("lexicalSubScopeIndex") instanceof Integer forwardScope
                            && forwardScope < parser.ctx.symbolTable.currentScopeIndex()
                            && WarningFlags.ckWarnForScope(parser.ctx.symbolTable, "closure")
                            && block != null
                            && varNode.getAnnotation("lexicalSubWarningFrame")
                                    instanceof Parser.LexicalSubWarningFrame owner) {
                        Set<String> referenced = new HashSet<>();
                        block.accept(new VariableCollectorVisitor(referenced));
                        for (String name : referenced) {
                            if (!name.startsWith("$")) continue;
                            SymbolTable.SymbolEntry captured = parser.ctx.symbolTable
                                    .getAllVisibleVariables().values().stream()
                                    .filter(candidate -> name.equals(candidate.name()))
                                    .findFirst().orElse(null);
                            if (captured != null && ("my".equals(captured.decl())
                                    || "state".equals(captured.decl()))) {
                                owner.warning = "Variable \"" + name + "\" is not available";
                                owner.location = parser.ctx.errorUtil
                                        .warningLocation(block.tokenIndex);
                                break;
                            }
                        }
                    }
                    String declaringPackage = (String) varNode.getAnnotation("declaringPackage");
                    String storageName = hiddenVarName;
                    if (!runtimeLexicalSub && declaringPackage != null && !hiddenVarName.contains("::")) {
                        storageName = declaringPackage + "::" + hiddenVarName;
                    }
                    // `sub name { ... }` fulfills a lexical declaration, but
                    // it is still a redefinition when that lexical slot already
                    // contains a body (as can happen when an eval recompiles
                    // the declaration).  Do not warn for a plain forward
                    // declaration whose slot is still empty.
                    if (varNode.getBooleanAnnotation("lexicalSubHasBody") && block != null
                            && WarningFlags.ckWarnForScope(parser.ctx.symbolTable, "redefine")) {
                        var locationInfo = parser.ctx.errorUtil
                                .getSourceLocationAccurate(parser.tokenIndex);
                        String location = " at " + locationInfo.fileName()
                                + " line " + locationInfo.lineNumber() + ".\n";
                        WarnDie.warn(new RuntimeScalar("Subroutine " + subName
                                        + " redefined" + location),
                                new RuntimeScalar(""));
                    }
                    // Create an anonymous sub that will be used to fill the lexical sub
                    // We need to compile this into a RuntimeCode object that can be executed
                    SubroutineNode anonSub = new SubroutineNode(
                            null,  // anonymous (no name)
                            prototype,
                            attributes,
                            block,
                            false,  // useTryCatch
                            parser.tokenIndex
                    );
                    // This ordinary `sub name { ... }` fulfills a lexical
                    // forward declaration.  Its storage remains anonymous,
                    // but caller()/recursion diagnostics must retain the
                    // lexical declaration's display name.
                    anonSub.setAnnotation("lexicalSubDisplayName", subName);

                    // Fill the compile-time storage created by the lexical
                    // forward declaration.
                    OperatorNode varRef = new OperatorNode("$",
                            new IdentifierNode(storageName, parser.tokenIndex),
                            parser.tokenIndex);
                    varRef.setAnnotation("hiddenVarName", hiddenVarName);
                    // State-sub storage is keyed by the declaration's
                    // persistent ID. A later ordinary `sub name { ... }`
                    // fulfills that declaration, so its compile-time
                    // assignment must use the same key rather than the
                    // default state slot.
                    if (lexicalEntry.decl().equals("state")
                            && varNode.operand instanceof OperatorNode innerNode) {
                        varRef.id = innerNode.id;
                    }

                    // A state forward declaration owns one cell per enclosing
                    // closure.  Define it only once in that cell; a my forward
                    // declaration is deliberately refreshed on each invocation.
                    String assignmentOperator = runtimeLexicalSub
                            && lexicalEntry.decl().equals("state") ? "//=" : "=";
                    BinaryOperatorNode assignment = new BinaryOperatorNode(
                            assignmentOperator, varRef, anonSub, parser.tokenIndex);

                    if (runtimeLexicalSub) {
                        if ("state".equals(lexicalEntry.decl())
                                && block != null
                                && varNode.getAnnotation("lexicalSubWarningFrame")
                                        instanceof Parser.LexicalSubWarningFrame owner
                                && canHoistRuntimeLexicalSubInit(parser, owner, block)) {
                            pendingLexicalSubInits
                                    .computeIfAbsent(owner, k -> new ArrayList<>())
                                    .add(new PendingLexicalSubInit(varNode, assignment));
                            ListNode result = new ListNode(parser.tokenIndex);
                            result.setAnnotation("compileTimeOnly", true);
                            return result;
                        }
                        // The declaration itself is emitted in the enclosing
                        // anonymous sub.  Filling it here must remain runtime
                        // work so each clone receives its own mutually
                        // recursive lexical code references.
                        return new ListNode(new ArrayList<>(List.of(assignment)),
                                parser.tokenIndex);
                    }

                    // Wrap the assignment in a BEGIN block so it executes at compile time
                    // This ensures that "sub name { }" inside another sub still fills the forward declaration immediately
                    List<Node> blockElements = new ArrayList<>();
                    blockElements.add(assignment);
                    BlockNode beginBlock = new BlockNode(blockElements, parser.tokenIndex);

                    // Execute the BEGIN block immediately during parsing
                    SpecialBlockParser.runSpecialBlock(parser, "BEGIN", beginBlock);

                    ListNode result = new ListNode(parser.tokenIndex);
                    result.setAnnotation("compileTimeOnly", true);
                    return result;
                }
            }
        }

        // - register the subroutine in the namespace
        // A package name may itself end with `::` (for example `package
        // Bear::`). Its members are then spelled `Bear::::member`: do not let
        // the ordinary package-prefix convention collapse that separator.
        String fullName = packageToUse.endsWith("::")
                ? packageToUse + "::" + subName
                : NameNormalizer.normalizeVariableName(subName, packageToUse);
        // Apply stash-alias resolution so `*Dst:: = *Src::; sub Dst::foo {}`
        // installs in Src::foo and reports "Src::foo" from caller(). The
        // resolution happens here (not in NameNormalizer) to avoid rewriting
        // compile-time read references that should keep pointing at their
        // original CvGV — only install-site names are resolved.
        fullName = GlobalVariable.resolveAliasedFqn(fullName);
        // GV flags belong to this name, not to a whole-glob alias target.
        String definitionGlobName = fullName;
        // A whole-glob alias has a canonical CV slot too. Defining `sub bar`
        // after `*bar = *foo` must replace that shared slot, but a later
        // CODE-only assignment can split the two CV slots while the other
        // typeglob slots remain aliased.
        fullName = GlobalVariable.resolveCodeDefinitionGlobAlias(fullName);
        if ("new".equals(subName)
                && (block == null || !block.getBooleanAnnotation("generatedClassConstructor"))) {
            int packageSeparator = fullName.lastIndexOf("::new");
            if (packageSeparator >= 0) {
                FieldRegistry.unregisterGeneratedConstructor(fullName.substring(0, packageSeparator));
            }
        }
        RuntimeScalar codeRef = GlobalVariable.defineGlobalCodeRef(fullName);
        InheritanceResolver.invalidateCache();
        
        // Check if we're redefining an existing subroutine that already has code.
        // In that case, create a NEW RuntimeCode so that saved code references
        // (from \&sub or can()) continue pointing to the old implementation.
        // This matches Perl's behavior where:
        //   my $orig = \&foo; sub foo { "new" }; $orig->() returns "old"
        boolean isRedefinition = false;
        boolean hasPriorPrototype = false;
        String oldPrototype = null;
        boolean isConstantSub = false;
        boolean isBuiltinSub = false;  // Java-registered (XS-like) methods don't trigger redefine warnings
        if (codeRef.value instanceof RuntimeCode existingCode) {
            oldPrototype = existingCode.prototype;
            hasPriorPrototype = oldPrototype != null;
            // Check if the existing code has actual implementation OR pending compilation
            // compilerSupplier != null means there's a lazy definition waiting to be compiled
            // InterpretedCode stores its executable body outside the base
            // RuntimeCode implementation fields and overrides defined().  Use
            // that polymorphic contract so a later named declaration replaces
            // an interpreted wrapper just as it replaces a JVM-compiled CV.
            // A glob that received a CODE reference by assignment counts as
            // already defined (Perl GvASSUMECV): defining it again warns and
            // installs a new CV even after `undef` emptied the old one.
            isRedefinition = existingCode.defined() || existingCode.codeObject != null
                    || (block != null && GlobalVariable.isAssumedCodeGlob(definitionGlobName));
            if (isRedefinition) {
                // Previous sub was compile-time constant iff prototype is "()". (Perl stores "()", not "")
                isConstantSub = existingCode.isConstantCv
                        || "()".equals(oldPrototype) || "".equals(oldPrototype);
                // Java-registered methods (via registerMethod) have isStatic=true and methodHandle set
                isBuiltinSub = existingCode.isStatic && existingCode.methodHandle != null;
            }
        }

        // Emit "Prototype mismatch" and "Subroutine redefined" warnings
        // Skip warnings for Java-registered (XS-like) built-in methods being overridden by Perl stubs
        if ((isRedefinition || hasPriorPrototype) && block != null && !isBuiltinSub
                && !block.getBooleanAnnotation("generatedClassConstructor")) {
            String location = "";
            if (parser.ctx.errorUtil != null) {
                int line = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex);
                location = " at " + parser.ctx.compilerOptions.fileName + " line " + line + ".\n";
            }

            // Prototype mismatch is a default warning (always on unless explicitly disabled)
            {
                // Perl format: "sub NAME: none vs (new)" or "sub NAME (old) vs none"
                // When prototype is null, display as ": none"; when defined, display as " (proto)"
                String oldDisplay = oldPrototype == null ? ": none" : " (" + oldPrototype + ")";
                String newDisplay = prototype == null ? "none" : "(" + prototype + ")";
                if (!prototypesMatch(oldPrototype, prototype)) {
                    String msg = "Prototype mismatch: sub " + fullName + oldDisplay + " vs " + newDisplay + location;
                    if (parser.ctx.symbolTable == null
                            || !parser.ctx.symbolTable.isWarningCategoryDisabled("syntax::prototype")) {
                        org.perlonjava.runtime.operators.WarnDie.warnWithCategoryByDefault(
                                new RuntimeScalar(msg), new RuntimeScalar(""), "syntax::prototype");
                    }
                }
            }

            // "Subroutine X redefined": ckWARN('redefine') - $^W or lexical 'redefine' in ${^WARNING_BITS}.
            // "Constant subroutine X redefined": still emitted when $^W is 0 (e.g. eval under local $^W=0);
            // only suppressed by lexical no warnings 'redefine' / no warnings. See perl5_t/t/comp/redef.t.
            if (isRedefinition) {
                if (isConstantSub) {
                    if (!Warnings.warningManager.isWarningDisabled("redefine")) {
                        String msg = "Constant subroutine " + subName + " redefined" + location;
                        org.perlonjava.runtime.operators.WarnDie.warn(
                                new RuntimeScalar(msg), new RuntimeScalar(""));
                    }
                } else if (WarningFlags.ckWarnForScope(parser.ctx.symbolTable, "redefine")) {
                    String msg = "Subroutine " + subName + " redefined" + location;
                    org.perlonjava.runtime.operators.WarnDie.warn(
                            new RuntimeScalar(msg), new RuntimeScalar(""));
                }
            }
        }

        // A declaration updates the existing CV's metadata.  Replacing it
        // would lose the fact that a body was already defined and incorrectly
        // let a late :lvalue declaration change that body.
        if (codeRef.value == null || (isRedefinition && block != null)) {
            // Keep the stash scalar cell, but replace its referent through the
            // ordinary slot transition. Directly assigning `value` leaves a
            // CODE_SLOT owner attached to the previous CV after redefinition.
            codeRef.set(new RuntimeScalar(new RuntimeCode(subName, attributes)));
        }
        // Mark as explicitly declared so *{glob}{CODE} returns this code ref.
        // In Perl 5, declared subs (even forward declarations) are visible via *{glob}{CODE}.
        if (codeRef.value instanceof RuntimeCode declaredCode) {
            declaredCode.isDeclared = true;
            declaredCode.returnsKeyValueHashSlice = hasKeyValueSliceResult(block);
            declaredCode.returnsIndexValueArraySlice = hasIndexValueArraySliceResult(block);
        }

        // Perl increments a package's mro generation whenever a named sub is
        // installed or replaced. Class::MOP uses this generation to decide
        // whether its local method map must be rebuilt; leaving it unchanged
        // makes namespace::autoclean treat newly compiled methods as imports.
        int lastSep = fullName.lastIndexOf("::");
        String definitionPackage = lastSep >= 0
                ? fullName.substring(0, lastSep)
                : packageToUse;
        org.perlonjava.runtime.perlmodule.Mro.incrementPackageGeneration(definitionPackage);

        // Register subroutine locations when debugger mode or $^P tracing requests them.
        if (DebugState.shouldTrackSubroutineLocations()
                && parser.ctx.errorUtil != null && block != null) {
            int startLine = parser.ctx.errorUtil.getLineNumber(block.tokenIndex);
            // Use current position as end for now (could track block end for accuracy)
            int endLine = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex);
            DebugState.registerSubroutine(fullName, parser.ctx.compilerOptions.fileName, startLine, endLine);
        }

        // Initialize placeholder metadata (accessed via codeRef.value)
        RuntimeCode placeholder = (RuntimeCode) codeRef.value;
        // Attribute handlers may replace the named CV's glob while retaining
        // the supplied code reference (for example, an audit wrapper captures
        // the original and installs an anonymous wrapper under the same name).
        // Keep a stable scalar reference to the definition CV before dispatch;
        // the live glob slot can be mutated by the handler.
        RuntimeScalar definitionCodeRef = new RuntimeScalar(placeholder);
        if (block != null && block.getAnnotation("signatureMinArgs") instanceof Integer minArgs) {
            placeholder.applySignatureMetadata(block);
        }
        if (block == null && placeholder.hasBodyDefinition
                && attributes != null && attributes.contains("lvalue")) {
            String location = "";
            if (parser.ctx.errorUtil != null) {
                int line = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex);
                location = " at " + parser.ctx.compilerOptions.fileName + " line " + line + ".\n";
            }
            org.perlonjava.runtime.operators.WarnDie.warn(
                    new RuntimeScalar("lvalue attribute ignored after the subroutine has been defined" + location),
                    new RuntimeScalar(""));
            attributes = new java.util.ArrayList<>(attributes);
            attributes.remove("lvalue");
        }
        placeholder.hasBodyDefinition |= block != null;
        if (block != null) {
            placeholder.cvOptree = org.perlonjava.frontend.analysis.CvOptree.fromBody(
                    block, parser.ctx.errorUtil);
        }
        placeholder.prototype = prototype;
        // Preserve existing attributes from forward declarations when the new definition
        // doesn't specify attributes. In Perl, `sub PS : lvalue; sub PS { }` preserves
        // the lvalue attribute. Only overwrite if the new definition specifies attributes.
        if (attributes != null && !attributes.isEmpty()) {
            placeholder.attributes = attributes;
        } else if (placeholder.attributes == null) {
            placeholder.attributes = attributes;
        }
        // else: preserve existing attributes (e.g., from forward declaration)

        // Split fullName into package/name so subName never contains "::".
        // The raw `subName` parameter may include package qualifiers (e.g. parsing
        // `sub Dst::foo { }` arrives here with subName="Dst::foo"), and fullName
        // may have been rewritten by a stash alias — always derive both halves
        // from fullName so caller()/set_subname see a consistent pair.
        placeholder.subName = lastSep >= 0 ? fullName.substring(lastSep + 2) : subName;
        // For `sub X::foo { }` in package main, packageName should be "X",
        // not "main". Set this before MODIFY_CODE_ATTRIBUTES so attribute
        // callbacks that introspect the half-compiled CV see the real CvSTASH.
        placeholder.packageName = lastSep >= 0
                ? fullName.substring(0, lastSep)
                : parser.ctx.symbolTable.getCurrentPackage();
        if (block != null) {
            // The original stash is retained only while a forward CV is still
            // undefined. Once a body is installed, B::CV must report the
            // package of that definition instead.
            placeholder.forwardReferencePackageName = null;
        }
        placeholder.isClassMethod = "method".equals(declaration)
                || (block != null && block.getBooleanAnnotation("isClassMethod"));
        placeholder.declaringClass = placeholder.isClassMethod ? placeholder.packageName : null;
        placeholder.generatedClassConstructor = block != null
                && block.getBooleanAnnotation("generatedClassConstructor");
        placeholder.classAdjustBlock = block != null
                && block.getBooleanAnnotation("classAdjustBlock");
        boolean literalConstantCv = isConstantCvBody(prototype, block);
        placeholder.isConstantCv = literalConstantCv;

        // Compile-time attribute handlers can inspect the still-lazy CV with
        // B::Deparse before compilerSupplier has materialized its body.  Give
        // attributed placeholders the exact source span that the compiled
        // RuntimeCode will receive.  Without this, file-backed named subs
        // inside an eval BLOCK can be mistaken for the enclosing block;
        // Attribute::Method then deparses its own :Method declaration back
        // into the replacement and recursively reapplies the attribute.
        // Source edits need exact boundaries before an ordinary lazy CV has
        // been invoked. String eval also needs a retained source because it
        // has no file that B::Deparse can read later.
        if (block != null && ((attributes != null && !attributes.isEmpty())
                || parser.parsingEvalString || !placeholder.cvOptree.sourceEditGroups().isEmpty())) {
            attachNamedSubDeparseMetadata(placeholder, parser, block);
        }

        // Call MODIFY_CODE_ATTRIBUTES if attributes are present
        // In Perl, this is called at compile time after the sub is defined.
        // The dispatch package is the CvSTASH of the existing code ref (if any),
        // not the current package. E.g., *Y::bar = \&X::foo; sub Y::bar : attr
        // dispatches X::MODIFY_CODE_ATTRIBUTES because the code ref's stash is X.
        if (attributes != null && !attributes.isEmpty()) {
            String attrPackage = (placeholder.packageName != null && !placeholder.packageName.isEmpty())
                    ? placeholder.packageName
                    : packageToUse;
            callModifyCodeAttributes(
                    attrPackage, definitionCodeRef, attributes, parser, declarationTokenIndex);
        }

        // B::CV->START line must be available before lazy compilation instantiates
        // the JVM/interpreted body — e.g. Fennec::Lite calls B::svref_2object($cr)
        // from _add_tests while registering coderefs.
        if (parser.ctx.errorUtil != null && block != null) {
            var loc = parser.ctx.errorUtil.getSourceLocationAccurate(block.tokenIndex);
            placeholder.cvStartFile = loc.fileName();
            placeholder.cvStartLine = loc.lineNumber();
        } else if (parser.ctx.compilerOptions != null
                && parser.ctx.compilerOptions.fileName != null) {
            placeholder.cvStartFile = parser.ctx.compilerOptions.fileName;
        }

        // Optimization - https://github.com/fglock/PerlOnJava/issues/8
        // Prepare capture variables
        Map<Integer, SymbolTable.SymbolEntry> outerVars = parser.ctx.symbolTable.getAllVisibleVariables();

        // Selective capture: only capture variables actually used in the sub body.
        // This prevents hitting JVM's 255 constructor argument limit for named subs
        // in modules like Perl::Tidy that have 200+ lexicals in scope.
        Set<String> usedVars = null;
        Set<String> explicitlyUsedVars;
        {
            Set<String> usedVarSet = new HashSet<>();
            Set<String> declaredVarSet = new LinkedHashSet<>();
            Map<String, String> declaredOurVarMap = new LinkedHashMap<>();
            VariableCollectorVisitor collector =
                    new VariableCollectorVisitor(
                            usedVarSet, declaredVarSet, declaredOurVarMap);
            block.accept(collector);
            placeholder.lexicalVariableNames = declaredVarSet;
            placeholder.declaredOurVariables = declaredOurVarMap.isEmpty()
                    ? null : declaredOurVarMap;
            // `our` aliases visible where the sub is defined. The filtered snapshot
            // below drops unused outer entries, so the definition-time symbol table
            // is the only complete source for these.
            Map<String, String> visibleOurs = parser.ctx.symbolTable.getVisibleOurRegistry();
            placeholder.ourVariableRegistry = visibleOurs.isEmpty()
                    ? null : new LinkedHashMap<>(visibleOurs);
            explicitlyUsedVars = usedVarSet;
            // Runtime eval may read lexicals from the sub's definition context.
            // Keep its broad capture set unless the collector proved the eval
            // source is a constant string that cannot name a lexical.
            if (!collector.requiresAllRuntimeLexicals()) {
                usedVars = usedVarSet;
            }
            placeholder.tracksRuntimeRegexLexicals =
                    collector.requiresAllRuntimeLexicals();
        }

        // A named sub nested in a signatured subroutine can mutate an outer
        // aggregate from a default expression. The nested body is compiled
        // independently, so its collector cannot see the enclosing signature
        // declaration as a local declaration; retain visible aggregates for
        // that closure even when selective capture found no direct reference.
        //
        // Do not apply that rule to the signatured sub itself: its own
        // signature parameters are visible while this method runs, but they
        // are local declarations, not closure cells. Capturing them shifts
        // the hidden lexical-sub pads which a direct lexical call resolves.
        // Keep this semantic decision on the block so the interpreter's
        // independently compiled closure can use the identical policy.
        if (usedVars != null && parser.parsingSignaturedSubroutine
                && block.getAnnotation("signatureMinArgs") == null) {
            usedVars = null;
            block.setAnnotation("captureAllOuterLexicals", Boolean.TRUE);
        }

        ArrayList<Class> classList = new ArrayList<>();
        ArrayList<Object> paramList = new ArrayList<>();
        ArrayList<String> capturedNames = new ArrayList<>();
        for (SymbolTable.SymbolEntry entry : outerVars.values()) {
            if (!entry.name().equals("@_") && !entry.decl().isEmpty()) {
                // Skip field declarations - they are not closure variables
                // Fields have "field" as their declaration type
                if (entry.decl().equals("field")) {
                    continue;
                }

                String sigil = entry.name().substring(0, 1);

                OperatorNode entryAst = entry.ast();
                String lexicalSubStorageName = entryAst == null ? null
                        : (String) entryAst.getAnnotation("lexicalSubName");
                boolean fileScopeLexicalSub = entryAst != null
                        && entryAst.getBooleanAnnotation("fileScopeLexicalSub");
                boolean lexicalSubReferenced = entryAst == null
                        ? explicitlyUsedVars.contains(entry.name())
                        : isLexicalSubStorageReferenced(
                                explicitlyUsedVars, entry.name(), entryAst);
                if (subName != null
                        && sigil.equals("&")
                        && lexicalSubStorageName != null
                        && entryAst.getBooleanAnnotation("runtimeLexicalSub")
                        && lexicalSubReferenced
                        && WarningFlags.ckWarnForScope(parser.ctx.symbolTable, "closure")) {
                    boolean enclosingSubIsAnonymous =
                            entryAst.getAnnotation("lexicalSubWarningFrame")
                                    instanceof Parser.LexicalSubWarningFrame owner
                                    && owner.anonymous;
                    String warning = enclosingSubIsAnonymous
                            ? "Subroutine \"&" + lexicalSubStorageName + "\" is not available"
                            : "Subroutine \"&" + lexicalSubStorageName + "\" will not stay shared";
                    WarnDie.warn(new RuntimeScalar(warning),
                            new RuntimeScalar(parser.ctx.errorUtil
                                    .warningLocation(block.tokenIndex)));
                }

                // Skip code references (subroutines/methods) - they are not captured as closure variables
                if (sigil.equals("&")) {
                    // A named package sub cannot retain a lexical sub's pad
                    // across independent calls to its enclosing scope.  Perl
                    // warns when the named sub closes over that lexical CV;
                    // lexical/anonymous subs are deliberately excluded because
                    // their closure cells are cloned with the outer closure.
                    if (subName != null
                            && ("my".equals(entry.decl()) || "state".equals(entry.decl()))
                            && (entryAst == null
                                || !entryAst.getBooleanAnnotation("lexicalMethodStorage"))
                            && (entryAst == null
                                || !entryAst.getBooleanAnnotation("runtimeLexicalSub"))
                            && !fileScopeLexicalSub
                            && lexicalSubReferenced
                            && WarningFlags.ckWarnForScope(parser.ctx.symbolTable, "closure")) {
                        WarnDie.warn(new RuntimeScalar("Subroutine \"" + entry.name()
                                        + "\" will not stay shared"),
                                new RuntimeScalar(parser.ctx.errorUtil
                                        .warningLocation(block.tokenIndex)));
                    }
                    continue;
                }

                // For generated methods (constructor, readers, writers), skip lexical sub/method hidden variables
                // These variables (like $priv__lexmethod_123) are implementation details
                // User-defined methods can capture them, but generated methods should not
                if (filterLexicalMethods) {
                    String varName = entry.name();
                    if (varName.contains("__lexmethod_") || varName.contains("__lexsub_")) {
                        continue;
                    }
                }

                // Skip variables not actually used in the sub body (selective capture optimization)
                if (usedVars != null && !usedVars.contains(entry.name())) {
                    continue;
                }

                String variableName = null;
                if (entry.decl().equals("our")) {
                    // Normalize variable name for 'our' declarations
                    variableName = NameNormalizer.normalizeVariableName(
                            entry.name().substring(1),
                            entry.perlPackage());
                } else if (entryAst != null
                        && entryAst.getBooleanAnnotation("lexicalSubStorage")) {
                    // File-scope `my sub` declarations install their hidden
                    // scalar storage in the declaring package while their
                    // compile-time BEGIN wrapper runs. Capturing a synthetic
                    // BEGIN-package cell here loses the installed CODE value
                    // when a named sub later calls that lexical sub.
                    variableName = NameNormalizer.normalizeVariableName(
                            entry.name().substring(1),
                            parser.ctx.symbolTable.getCurrentPackage());
                } else {
                    OperatorNode ast = entry.ast();
                    // For state variables, the persistent-variable id is already
                    // assigned (see OperatorParser "state" handling). Reuse it so
                    // that the storage key here matches the key used by the state
                    // initializer / retrieveStateScalar (which also use ast.id).
                    int beginId;
                    if ("state".equals(entry.decl()) && ast != null && ast.id != 0) {
                        beginId = ast.id;
                        RuntimeCode.evalBeginIds().putIfAbsent(ast, beginId);
                    } else if (ast == null && RuntimeCode.getEvalRuntimeContext() != null) {
                        // Eval STRING gives AST-less captured pads a stable
                        // identity based on the eval scope and lexical entry.
                        // Using the shared null AST key here aliases them to an
                        // unrelated BEGIN cell and generated named subs see an
                        // empty or stale value.
                        beginId = RuntimeCode.evalBeginId(entry);
                    } else {
                        beginId = RuntimeCode.evalBeginIds().computeIfAbsent(
                                ast,
                                k -> EmitterMethodCreator.classCounter.getAndIncrement());
                    }
                    String capturedName = entry.name().substring(1);
                    if (ast != null
                            && ast.getAnnotation("functionParametersOuterBinding") instanceof String sourceName
                            && sourceName.length() > 1
                            && sourceName.charAt(0) == sigil.charAt(0)) {
                        capturedName = sourceName.substring(1);
                    }
                    // This is an internal lexical-storage key, not a Perl package
                    // variable lookup. NameNormalizer intentionally forces names such as
                    // STDERR and ARGV into main::, which would make `my $STDERR` captured
                    // by a named sub alias the package glob instead of its lexical cell.
                    variableName = PersistentVariable.beginPackage(beginId)
                            + "::" + capturedName;
                }
                // Determine the class type based on the sigil
                classList.add(
                        switch (sigil) {
                            case "$" -> RuntimeScalar.class;
                            case "%" -> RuntimeHash.class;
                            case "@" -> RuntimeArray.class;
                            default -> throw new IllegalStateException("Unexpected value: " + sigil);
                        }
                );
                // Add the corresponding global variable to the parameter list
                Object capturedVar = switch (sigil) {
                    case "$" -> GlobalVariable.getGlobalVariable(variableName);
                    case "%" -> GlobalVariable.getGlobalHash(variableName);
                    case "@" -> GlobalVariable.getGlobalArray(variableName);
                    default -> throw new IllegalStateException("Unexpected value: " + sigil);
                };
                paramList.add(capturedVar);
                // Eval STRING requires conservatively retaining every visible
                // runtime value, but that implementation capture is not a
                // semantic closure edge. Record only names explicitly used by
                // the sub AST for lifecycle decisions.
                capturedNames.add((!entry.decl().equals("our") || isEvalSeedLexical(entry))
                        && explicitlyUsedVars.contains(entry.name())
                        ? entry.name() : null);
                // System.out.println("Capture " + entry.decl() + " " + entry.name() + " as " + variableName);
            }
        }
        // The body of a named sub is compiled lazily, but its closure already
        // owns captured lexicals at definition time. Weak-ref cleanup must be
        // able to see those captures before the first call (Sub::Defer's named
        // lvalue wrapper queries its weak metadata before invoking the wrapper).
        installClosureCaptureMetadata(placeholder, capturedNames, paramList);

        // Create a new EmitterContext for generating bytecode
        // Create a filtered snapshot that excludes field declarations and code references
        // Fields cause bytecode generation issues when present in the symbol table
        // Code references (&) should not be captured as closure variables
        ScopedSymbolTable filteredSnapshot = new ScopedSymbolTable();
        filteredSnapshot.enterScope();

        // Copy all visible variables except field declarations and code references
        // IMPORTANT: Use the 4-argument version to preserve the original perlPackage
        // This is critical for 'our' variables which must retain their declared package
        // for correct global lookup (especially with the 'local' fix)
        //
        // NOTE: We apply usedVars filtering here too, but we must preserve the first
        // entries that correspond to skipVariables (3 slots: this, @_, wantarray).
        // The outerVars loop (classList/paramList) skips @_ and empty-decl entries,
        // so those entries only appear in filteredSnapshot as "padding" for the
        // skipVariables slots. We must always include them.
        Map<Integer, SymbolTable.SymbolEntry> visibleVars = parser.ctx.symbolTable.getAllVisibleVariables();
        Map<Integer, Integer> sourceLexicalSlotMap = new HashMap<>();
        int addedCount = 0;
        for (SymbolTable.SymbolEntry entry : visibleVars.values()) {
            // Skip field declarations when creating snapshot for bytecode generation
            if (entry.decl().equals("field")) {
                continue;
            }
            // Skip code references (subroutines) - they should not be captured as closure variables
            String sigil = entry.name().substring(0, 1);
            if (sigil.equals("&")) {
                continue;
            }
            // Determine if this entry is a "padding" entry (would be skipped by classList loop)
            // These correspond to the skipVariables slots and must always be included
            boolean isPadding = entry.name().equals("@_") || entry.decl().isEmpty();
            // Skip variables not actually used in the sub body (selective capture optimization)
            // but always keep padding entries
            if (!isPadding && usedVars != null && !usedVars.contains(entry.name())) {
                continue;
            }
            // EvalStringHandler exposes captured interpreter cells through a
            // short-lived synthetic BEGIN-package alias so this parser can
            // resolve named-sub lexicals.  The generated sub must compile that
            // entry as a lexical constructor field, not as an ordinary `our`
            // lookup: the alias is removed after eval compilation and a later
            // global lookup would create an unrelated scalar cell.
            int filteredIndex;
            if (isEvalSeedLexical(entry)) {
                filteredIndex = filteredSnapshot.addVariable(entry.name(), "my", null, entry.ast());
            } else {
                filteredIndex = filteredSnapshot.addVariable(
                        entry.name(), entry.decl(), entry.perlPackage(), entry.ast());
            }
            sourceLexicalSlotMap.put(entry.index(), filteredIndex);
            addedCount++;
        }

        // Clone the current package
        filteredSnapshot.setCurrentPackage(parser.ctx.symbolTable.getCurrentPackage(),
                parser.ctx.symbolTable.currentPackageIsClass());

        // Clone the current subroutine
        filteredSnapshot.setCurrentSubroutine(parser.ctx.symbolTable.getCurrentSubroutine());

        java.util.BitSet definitionWarningFlags =
                block.getAnnotation("definitionWarningFlags") instanceof java.util.BitSet bits
                        ? (java.util.BitSet) bits.clone()
                        : (java.util.BitSet) parser.ctx.symbolTable.warningFlagsStack.peek().clone();
        java.util.BitSet definitionWarningFatalFlags =
                block.getAnnotation("definitionWarningFatalFlags") instanceof java.util.BitSet bits
                        ? (java.util.BitSet) bits.clone()
                        : (java.util.BitSet) parser.ctx.symbolTable.warningFatalStack.peek().clone();
        java.util.BitSet definitionWarningDisabledFlags =
                block.getAnnotation("definitionWarningDisabledFlags") instanceof java.util.BitSet bits
                        ? (java.util.BitSet) bits.clone()
                        : (java.util.BitSet) parser.ctx.symbolTable.warningDisabledStack.peek().clone();
        int definitionFeatureFlags =
                block.getAnnotation("definitionFeatureFlags") instanceof Integer value
                        ? value
                        : parser.ctx.symbolTable.featureFlagsStack.peek();
        int definitionStrictOptions =
                block.getAnnotation("definitionStrictOptions") instanceof Integer value
                        ? value
                        : SpecialBlockParser.runtimeStrictOptions(
                                parser.ctx.symbolTable, parser.parsingEvalString);
        placeholder.lexicalHints = definitionStrictOptions;
        Object definitionDisabledCategories =
                block.getAnnotation("definitionDisabledWarningCategories");
        if (definitionDisabledCategories instanceof java.util.Set<?> categories) {
            java.util.Set<String> names = new java.util.LinkedHashSet<>();
            for (Object category : categories) {
                if (category instanceof String name) names.add(name);
            }
            placeholder.setLexicalDisabledWarningCategories(names);
        }

        // Preserve only the lexical constant-CV form installed through an
        // anonymous glob during a preceding BEGIN.  This excludes ordinary
        // anonymous callbacks such as overload handlers.
        Node foldedBody = ConstantFoldingVisitor.foldAnonymousLexicalGlobConstants(
                block, parser.ctx.symbolTable.getCurrentPackage());
        BlockNode compilationBlock = foldedBody instanceof BlockNode folded ? folded : block;
        compilationBlock.setAnnotation("compiledSubroutineName", fullName);

        // Clone warning flags (critical for 'no warnings' pragmas)
        filteredSnapshot.invalidateWarningBitsCache();
        filteredSnapshot.warningFlagsStack.pop(); // Remove the initial value pushed by enterScope
        filteredSnapshot.warningFlagsStack.push(definitionWarningFlags);

        // Clone fatal warning flags (critical for 'use warnings FATAL' pragmas)
        filteredSnapshot.warningFatalStack.pop();
        filteredSnapshot.warningFatalStack.push(definitionWarningFatalFlags);

        // Clone disabled warning flags (critical for 'no warnings' pragmas)
        filteredSnapshot.warningDisabledStack.pop();
        filteredSnapshot.warningDisabledStack.push(definitionWarningDisabledFlags);

        // Clone feature flags (critical for 'use feature' pragmas like refaliasing)
        filteredSnapshot.featureFlagsStack.pop(); // Remove the initial value pushed by enterScope
        filteredSnapshot.featureFlagsStack.push(definitionFeatureFlags);

        // Clone strict options (critical for 'use strict' pragma)
        filteredSnapshot.strictOptionsStack.pop(); // Remove the initial value pushed by enterScope
        filteredSnapshot.strictOptionsStack.push(definitionStrictOptions);

        EmitterContext newCtx = new EmitterContext(
                new JavaClassInfo(),
                filteredSnapshot,
                null,
                null,
                RuntimeContextType.RUNTIME,
                true,
                parser.ctx.errorUtil,
                parser.ctx.compilerOptions,
                new RuntimeArray()
        );
        TempLocalCountVisitor lexicalCount = new TempLocalCountVisitor();
        compilationBlock.accept(lexicalCount);
        // Preserve the normal lazy named-sub layout for small pads. Large pads
        // exceed the emitter's local-slot safety margin and need explicit mapping.
        if (lexicalCount.getLexicalDeclarations().size()
                > TempLocalCountVisitor.LOCAL_SLOT_SAFETY_MARGIN) {
            newCtx.sourceLexicalSlotMap = sourceLexicalSlotMap;
        }

        // Hybrid lazy/eager compilation approach:
        // - Keep lazy compilation for normal code (preserves test compatibility)
        // - The Supplier tries createRuntimeCode() which handles both normal compilation and interpreter fallback
        // - For InterpretedCode, we replace codeRef.value (not just code fields)

        Supplier<Void> subroutineCreationTaskSupplier = () -> {
            try (PerlLanguageProvider.CompilationLockGuard ignored =
                         PerlLanguageProvider.acquireCompilationLock()) {
            // A second first caller may have waited for the first materializer.
            // Recheck publication under the same lock before compiling again.
            if (placeholder.compilerSupplier == null) {
                return null;
            }
            // Try unified API (returns RuntimeCode - either CompiledCode or InterpretedCode)
            if (placeholder.attributes != null && placeholder.attributes.contains("lvalue")) {
                compilationBlock.setAnnotation("subroutineIsLvalue", true);
            }
            RuntimeCode runtimeCode =
                    EmitterMethodCreator.createRuntimeCode(newCtx, compilationBlock, false);
            placeholder.stableHashMutationMethodKeys =
                    runtimeCode.stableHashMutationMethodKeys;
            placeholder.setJvmClosureFrameRequired(
                    runtimeCode.requiresJvmClosureFrame());
            placeholder.setPristineArgsSnapshotRequired(
                    runtimeCode.requiresPristineArgsSnapshot());

            // The callable published in the symbol table is the placeholder,
            // not the temporary backend object returned by the factory. Keep
            // signature metadata on that stable object so both JVM and
            // interpreter calls validate named arguments at the boundary.
            placeholder.signatureNamedParams = runtimeCode.signatureNamedParams;
            placeholder.signatureRequiredNamedParams = runtimeCode.signatureRequiredNamedParams;
            placeholder.signatureInvocants = runtimeCode.signatureInvocants;
            placeholder.signaturePositionalRequired = runtimeCode.signaturePositionalRequired;
            placeholder.signaturePositionalOptional = runtimeCode.signaturePositionalOptional;
            placeholder.signatureNamedRequired = runtimeCode.signatureNamedRequired;
            placeholder.signatureNamedOptional = runtimeCode.signatureNamedOptional;
            placeholder.signatureParameterTypes = runtimeCode.signatureParameterTypes;
            placeholder.signatureParameterTypeObjects = runtimeCode.signatureParameterTypeObjects;
            placeholder.signatureParameterTypeObjectVariables =
                    runtimeCode.signatureParameterTypeObjectVariables;
            placeholder.signaturePositionalCount = runtimeCode.signaturePositionalCount;
            placeholder.signatureSlurpySigil = runtimeCode.signatureSlurpySigil;
            placeholder.signatureSlurpyName = runtimeCode.signatureSlurpyName;
            placeholder.signatureSubName = runtimeCode.signatureSubName;
            placeholder.signatureKeyword = runtimeCode.signatureKeyword;

            Map<String, String> compiledOurRegistry = runtimeCode.ourVariableRegistry;
            if (compiledOurRegistry == null || compiledOurRegistry.isEmpty()) {
                compiledOurRegistry = newCtx.symbolTable.getVisibleOurRegistry();
            }
            Map<String, String> mergedOurRegistry = new LinkedHashMap<>();
            if (compiledOurRegistry != null) mergedOurRegistry.putAll(compiledOurRegistry);
            if (placeholder.ourVariableRegistry != null) {
                mergedOurRegistry.putAll(placeholder.ourVariableRegistry);
            }
            placeholder.ourVariableRegistry = mergedOurRegistry.isEmpty()
                    ? null : mergedOurRegistry;

            try {
                if (runtimeCode instanceof CompiledCode compiledCode) {
                    // CompiledCode path - fill in the existing placeholder
                    Class<?> generatedClass = compiledCode.generatedClass;

                    // Prepare constructor with the captured variable types
                    Class<?>[] parameterTypes = classList.toArray(new Class<?>[0]);
                    Constructor<?> constructor = generatedClass.getConstructor(parameterTypes);

                    // PadWalker::set_closed_over can replace captures before
                    // the first invocation materializes this lazy named CV.
                    // Use the live capture map just as the interpreter path
                    // does, so the generated closure receives those cells.
                    List<Object> materializedCaptures = closureCapturesForMaterialization(
                            placeholder, capturedNames, paramList);
                    Object[] parameters = materializedCaptures.toArray();
                    placeholder.codeObject = constructor.newInstance(parameters);

                    // Set the PerlSubroutine interface for direct invocation
                    placeholder.subroutine = (PerlSubroutine) placeholder.codeObject;

                    // Set the __SUB__ instance field to codeRef
                    Field field = placeholder.codeObject.getClass().getDeclaredField("__SUB__");
                    field.set(placeholder.codeObject, definitionCodeRef);

                    installClosureCaptureMetadata(
                            placeholder, capturedNames, materializedCaptures);
                    placeholder.cvStartFile = compiledCode.cvStartFile;
                    placeholder.cvStartLine = compiledCode.cvStartLine;
                    compiledCode.transferPadConstantTreeTo(placeholder);

                } else if (runtimeCode instanceof InterpretedCode interpretedCode) {
                    // InterpretedCode path - update placeholder in-place (not replace codeRef.value)
                    // This is critical: hash assignments copy RuntimeScalar but share the same
                    // RuntimeCode value object. If we replace codeRef.value, hash copies won't see
                    // the update. By setting subroutine/codeObject on the placeholder, ALL
                    // references (including hash copies) will see the compiled code.

                    // Set captured variables if there are any
                    List<Object> materializedCaptures = closureCapturesForMaterialization(
                            placeholder, capturedNames, paramList);
                    if (!materializedCaptures.isEmpty()) {
                        Object[] parameters = materializedCaptures.toArray();
                        RuntimeBase[] capturedVars =
                                new RuntimeBase[parameters.length];
                        for (int i = 0; i < parameters.length; i++) {
                            capturedVars[i] = (RuntimeBase) parameters[i];
                        }
                        interpretedCode = interpretedCode.withCapturedVars(capturedVars);
                    }

                    // Copy metadata from the placeholder
                    interpretedCode.prototype = placeholder.prototype;
                    interpretedCode.attributes = placeholder.attributes;
                    interpretedCode.subName = placeholder.subName;
                    interpretedCode.packageName = placeholder.packageName;
                    interpretedCode.isClassMethod = placeholder.isClassMethod;
                    interpretedCode.declaringClass = placeholder.declaringClass;
                    interpretedCode.generatedClassConstructor = placeholder.generatedClassConstructor;
                    interpretedCode.classAdjustBlock = placeholder.classAdjustBlock;
                    interpretedCode.isConstantCv = placeholder.isConstantCv;
                    interpretedCode.lexicalVariableNames = placeholder.lexicalVariableNames;
                    interpretedCode.ourVariableRegistry = placeholder.ourVariableRegistry;
                    interpretedCode.declaredOurVariables = placeholder.declaredOurVariables;
                    interpretedCode.lexicalAliases = placeholder.lexicalAliases;

                    if (interpretedCode.isConstantCv) {
                        interpretedCode.cacheConstantCvValue();
                        if (literalConstantCv) {
                            placeholder.constantValue = interpretedCode.constantValue;
                        }
                    }

                    // Set the __SUB__ field for self-reference
                    interpretedCode.__SUB__ = definitionCodeRef;

                    // Set PerlSubroutine interface for direct invocation
                    // InterpretedCode implements PerlSubroutine, so we can use it directly
                    placeholder.subroutine = interpretedCode;
                    placeholder.codeObject = interpretedCode;
                    installClosureCaptureMetadata(placeholder, materializedCaptures);
                    placeholder.cvStartFile = interpretedCode.cvStartFile;
                    placeholder.cvStartLine = interpretedCode.cvStartLine;
                    // The published placeholder is the Perl-owned CV. Move
                    // the interpreter optree's constant edges onto it so the
                    // temporary executable wrapper cannot pin pad literals.
                    interpretedCode.transferPadConstantTreeTo(placeholder);
                }
            } catch (VerifyError ve) {
                // VerifyError extends Error (not Exception), so it's not caught by catch(Exception).
                // This happens when JVM verification fails for the compiled class during deferred
                // instantiation (constructor.newInstance()). The class was accepted by defineClass()
                // but the verifier rejected it at link time due to StackMapTable inconsistencies
                // (e.g., local variable slot type conflicts in complex methods).
                // Fall back to interpreter for this subroutine.
                if (System.getenv("JPERL_DISABLE_INTERPRETER_FALLBACK") != null) {
                    throw ve;
                }
                boolean showFallback = System.getenv("JPERL_SHOW_FALLBACK") != null;
                if (showFallback) {
                    System.err.println("Note: JVM VerifyError during subroutine instantiation, recompiling with interpreter.");
                }
                InterpretedCode interpretedCode = EmitterMethodCreator.compileToInterpreter(
                        compilationBlock, newCtx, false);

                // Set captured variables if there are any
                List<Object> materializedCaptures = closureCapturesForMaterialization(
                        placeholder, capturedNames, paramList);
                if (!materializedCaptures.isEmpty()) {
                    Object[] parameters = materializedCaptures.toArray();
                    RuntimeBase[] capturedVars = new RuntimeBase[parameters.length];
                    for (int i = 0; i < parameters.length; i++) {
                        capturedVars[i] = (RuntimeBase) parameters[i];
                    }
                    interpretedCode = interpretedCode.withCapturedVars(capturedVars);
                }

                // Copy metadata from the placeholder
                interpretedCode.prototype = placeholder.prototype;
                interpretedCode.attributes = placeholder.attributes;
                interpretedCode.subName = placeholder.subName;
                interpretedCode.packageName = placeholder.packageName;
                interpretedCode.isClassMethod = placeholder.isClassMethod;
                interpretedCode.declaringClass = placeholder.declaringClass;
                interpretedCode.generatedClassConstructor = placeholder.generatedClassConstructor;
                interpretedCode.classAdjustBlock = placeholder.classAdjustBlock;
                interpretedCode.isConstantCv = placeholder.isConstantCv;
                interpretedCode.lexicalVariableNames = placeholder.lexicalVariableNames;
                interpretedCode.ourVariableRegistry = placeholder.ourVariableRegistry;
                interpretedCode.declaredOurVariables = placeholder.declaredOurVariables;
                interpretedCode.lexicalAliases = placeholder.lexicalAliases;
                if (interpretedCode.isConstantCv) {
                    interpretedCode.cacheConstantCvValue();
                    if (literalConstantCv) {
                        placeholder.constantValue = interpretedCode.constantValue;
                    }
                }
                interpretedCode.__SUB__ = definitionCodeRef;
                placeholder.subroutine = interpretedCode;
                placeholder.codeObject = interpretedCode;
                installClosureCaptureMetadata(placeholder, materializedCaptures);
                placeholder.cvStartFile = interpretedCode.cvStartFile;
                placeholder.cvStartLine = interpretedCode.cvStartLine;
                interpretedCode.transferPadConstantTreeTo(placeholder);
            } catch (Exception e) {
                // Handle any exceptions during subroutine creation
                throw new PerlCompilerException("Subroutine error: " + e.getMessage());
            }

            // Clear the compilerSupplier once done (use the captured placeholder variable)
            // This prevents the Supplier from being invoked multiple times
            placeholder.compilerSupplier = null;
            return null;
            }
        };

        // Store the supplier in the placeholder
        placeholder.compilerSupplier = subroutineCreationTaskSupplier;

        ListNode result = new ListNode(parser.tokenIndex);
        result.setAnnotation("compileTimeOnly", true);
        return result;
    }

    private static boolean canHoistRuntimeLexicalSubInit(
            Parser parser, Parser.LexicalSubWarningFrame owner, BlockNode block) {
        if (parser.lexicalSubWarningFrames == null || parser.lexicalSubWarningFrames.isEmpty()) {
            return false;
        }
        Iterator<Parser.LexicalSubWarningFrame> frames = parser.lexicalSubWarningFrames.iterator();
        if (!frames.hasNext()) {
            return false;
        }
        // Skip the current subroutine's own frame; hoisting only applies when
        // the definition is inside at least one nested subroutine within `owner`.
        frames.next();
        Integer minIntermediateStartVarIndex = null;
        boolean foundOwner = false;
        while (frames.hasNext()) {
            Parser.LexicalSubWarningFrame frame = frames.next();
            if (frame == owner) {
                foundOwner = true;
                break;
            }
            Integer startIdx = lexicalSubFrameStartVarIndex.get(frame);
            if (startIdx == null) {
                return false;
            }
            if (minIntermediateStartVarIndex == null || startIdx < minIntermediateStartVarIndex) {
                minIntermediateStartVarIndex = startIdx;
            }
        }
        if (!foundOwner || minIntermediateStartVarIndex == null) {
            return false;
        }
        Set<String> usedVars = new HashSet<>();
        Set<String> declaredVars = new LinkedHashSet<>();
        Map<String, String> declaredOurVars = new LinkedHashMap<>();
        VariableCollectorVisitor collector =
                new VariableCollectorVisitor(usedVars, declaredVars, declaredOurVars);
        block.accept(collector);
        if (collector.requiresAllRuntimeLexicals()) {
            return false;
        }
        for (String varName : usedVars) {
            if (declaredVars.contains(varName)) {
                continue;
            }
            SymbolTable.SymbolEntry entry = parser.ctx.symbolTable.getSymbolEntry(varName);
            if (entry != null
                    && ("my".equals(entry.decl()) || "state".equals(entry.decl()))
                    && entry.index() != null
                    && entry.index() >= minIntermediateStartVarIndex) {
                return false;
            }
        }
        return true;
    }

    private static boolean insertAfterDeclaration(
            List<Node> elements, OperatorNode declaration, Node assignment) {
        if (elements == null) {
            return false;
        }
        for (int i = 0; i < elements.size(); i++) {
            Node element = elements.get(i);
            if (element == declaration) {
                elements.add(i + 1, assignment);
                return true;
            }
            if (element instanceof BlockNode nestedBlock) {
                if (insertAfterDeclaration(nestedBlock.elements, declaration, assignment)) {
                    return true;
                }
            } else if (element instanceof ListNode nestedList && nestedList.handle == null) {
                if (insertAfterDeclaration(nestedList.elements, declaration, assignment)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isLexicalSubStorageReferenced(
            Set<String> referencedVariables, String lexicalStorageName) {
        if (referencedVariables.contains(lexicalStorageName)) return true;
        String unqualified = lexicalStorageName.startsWith("$")
                ? lexicalStorageName.substring(1) : lexicalStorageName;
        return referencedVariables.stream()
                .anyMatch(reference -> reference.startsWith("$")
                        && reference.endsWith("::" + unqualified));
    }

    private static boolean isLexicalSubStorageReferenced(
            Set<String> referencedVariables, String lexicalStorageName,
            OperatorNode lexicalSubDeclaration) {
        if (isLexicalSubStorageReferenced(referencedVariables, lexicalStorageName)) return true;
        if (lexicalSubDeclaration == null) return false;
        Object hiddenVarName = lexicalSubDeclaration.getAnnotation("hiddenVarName");
        return hiddenVarName instanceof String name
                && isLexicalSubStorageReferenced(referencedVariables, "$" + name);
    }



    private static void attachNamedSubDeparseMetadata(
            RuntimeCode placeholder, Parser parser, BlockNode block) {
        if (parser.ctx.errorUtil == null || parser.ctx.compilerOptions == null) {
            return;
        }
        String source = parser.parsingEvalString ? parser.ctx.errorUtil.getRawSourceText() : null;
        if (source == null) {
            source = parser.ctx.compilerOptions.deparseSourceCode != null
                    ? parser.ctx.compilerOptions.deparseSourceCode
                    : parser.ctx.compilerOptions.code;
        }
        if (source == null || source.isEmpty()) {
            return;
        }
        Object endValue = block.getAnnotation("subroutineSourceEndTokenIndex");
        int startToken = block.getIndex();
        int endToken = endValue instanceof Integer value ? value : -1;
        placeholder.deparseSourceText = source;
        placeholder.deparseSourceOffset = parser.ctx.errorUtil.getSourceOffset(startToken);
        placeholder.deparseSourceEnd = endToken >= 0
                ? parser.ctx.errorUtil.getSourceOffset(endToken) : -1;

    }

    private static void installClosureCaptureMetadata(RuntimeCode code, List<Object> capturedValues) {
        installClosureCaptureMetadata(code, null, capturedValues);
    }

    private static boolean isEvalSeedLexical(SymbolTable.SymbolEntry entry) {
        return "our".equals(entry.decl())
                && entry.perlPackage() != null
                && entry.perlPackage().startsWith("PerlOnJava::_BEGIN_");
    }

    /**
     * Lazy compilation can happen after an ithread snapshot. The supplier's
     * captured paramList still names parent cells, while the cloned placeholder
     * already records the corresponding child cells by lexical name.
     */
    private static List<Object> closureCapturesForMaterialization(
            RuntimeCode code, List<String> capturedNames, List<Object> capturedValues) {
        if (capturedValues == null || capturedValues.isEmpty()
                || code.closedOverVariables == null || code.closedOverVariables.isEmpty()) {
            return capturedValues;
        }
        ArrayList<Object> result = new ArrayList<>(capturedValues);
        for (int i = 0; i < result.size() && i < capturedNames.size(); i++) {
            String name = capturedNames.get(i);
            if (name != null && code.closedOverVariables.containsKey(name)) {
                result.set(i, code.closedOverVariables.get(name));
            }
        }
        return result;
    }

    private static void installClosureCaptureMetadata(
            RuntimeCode code, List<String> capturedNames, List<Object> capturedValues) {
        // Named subs populate their stash scalar in place. Its CODE_SLOT
        // identity is the persistent owner proof even though installation did
        // not pass through RuntimeGlob's value-replacement path.
        if (code != null && code.hasStashCodeSlotOwner()) {
            code.hadStashRef = true;
        }
        if (code != null) {
            code.captureFieldsRecorded = true;
        }
        if (code == null || capturedValues == null || capturedValues.isEmpty()
                || code.capturedScalars != null || code.capturedAggregates != null) {
            return;
        }

        ArrayList<RuntimeScalar> capturedScalars = new ArrayList<>();
        ArrayList<PerlOwnerSlot> capturedScalarOwnerSlots = new ArrayList<>();
        ArrayList<RuntimeBase> capturedAggregates = new ArrayList<>();
        ArrayList<PerlOwnerSlot> capturedAggregateOwnerSlots = new ArrayList<>();
        for (int i = 0; i < capturedValues.size(); i++) {
            Object value = capturedValues.get(i);
            // Dynamic eval keeps broad implementation captures so its source
            // can resolve lexical names at runtime. Those cells are not
            // semantic closure edges unless the sub body references them
            // directly; do not let the owner ledger extend their lifetime.
            if (capturedNames == null || i >= capturedNames.size()
                    || capturedNames.get(i) == null) {
                continue;
            }
            if (capturedNames != null && i < capturedNames.size()
                    && capturedNames.get(i) != null && value instanceof RuntimeBase runtimeValue) {
                if (code.closedOverVariables == null) {
                    code.closedOverVariables = new HashMap<>();
                }
                code.closedOverVariables.put(capturedNames.get(i), runtimeValue);
            }
            if (value instanceof RuntimeScalar scalar) {
                capturedScalars.add(scalar);
                capturedScalarOwnerSlots.add(scalar.retainClosureCaptureSlot(code));
            } else if (value instanceof RuntimeArray || value instanceof RuntimeHash) {
                RuntimeBase aggregate = (RuntimeBase) value;
                capturedAggregates.add(aggregate);
                capturedAggregateOwnerSlots.add(aggregate.retainClosureCaptureOwner(code));
            }
        }
        if (!capturedScalars.isEmpty()) {
            code.capturedScalars = capturedScalars.toArray(new RuntimeScalar[0]);
            code.capturedScalarOwnerSlots =
                    capturedScalarOwnerSlots.toArray(new PerlOwnerSlot[0]);
        }
        if (!capturedAggregates.isEmpty()) {
            code.capturedAggregates = capturedAggregates.toArray(new RuntimeBase[0]);
            code.capturedAggregateOwnerSlots =
                    capturedAggregateOwnerSlots.toArray(new PerlOwnerSlot[0]);
        }
        if ((!capturedScalars.isEmpty() || !capturedAggregates.isEmpty())
                && code.isRefCountUntracked()) {
            code.startRefCountTracking();
        }
    }

    /**
     * Call MODIFY_CODE_ATTRIBUTES on the package if it exists.
     * In Perl, when a subroutine is defined with attributes (sub foo : Attr { }),
     * the package's MODIFY_CODE_ATTRIBUTES method is called at compile time with
     * ($package, \&code, @attributes). If it returns any values, those are
     * unrecognized attributes and an error is thrown.
     *
     * If no MODIFY_CODE_ATTRIBUTES handler exists, non-built-in attributes
     * are rejected with an error.
     */
    private static void callModifyCodeAttributes(String packageName, RuntimeScalar codeRef,
                                                  List<String> attributes, Parser parser,
                                                  int declTokenIndex) {
        // Built-in CODE attributes that are always recognized
        java.util.Set<String> builtinAttrs = java.util.Set.of("lvalue", "method", "const");

        // Filter out built-in and prototype(...) attributes — these are always valid
        List<String> nonBuiltinAttrs = new java.util.ArrayList<>();
        for (String attr : attributes) {
            String name = attr;
            if (name.startsWith("-")) name = name.substring(1);
            // Strip (args) for matching
            int parenIdx = name.indexOf('(');
            String baseName = parenIdx >= 0 ? name.substring(0, parenIdx) : name;
            if (!builtinAttrs.contains(baseName) && !baseName.equals("prototype")) {
                nonBuiltinAttrs.add(attr);
            }
        }

        // If all attributes are built-in, nothing more to check
        if (nonBuiltinAttrs.isEmpty()) {
            return;
        }

        // Check if the package has MODIFY_CODE_ATTRIBUTES
        RuntimeArray canArgs = new RuntimeArray();
        RuntimeArray.push(canArgs, new RuntimeScalar(packageName));
        RuntimeArray.push(canArgs, new RuntimeScalar("MODIFY_CODE_ATTRIBUTES"));

        boolean previousAutoloadEnabled = InheritanceResolver.isAutoloadEnabled();
        InheritanceResolver.setAutoloadEnabled(false);
        RuntimeList codeList;
        try {
            codeList = Universal.can(canArgs, RuntimeContextType.SCALAR);
        } finally {
            InheritanceResolver.setAutoloadEnabled(previousAutoloadEnabled);
        }

        boolean hasHandler = codeList.size() == 1 && codeList.getFirst().getBoolean();

        if (hasHandler) {
            RuntimeScalar method = codeList.getFirst();
            // Build args: ($package, \&code, @attributes)
            RuntimeArray callArgs = new RuntimeArray();
            RuntimeArray.push(callArgs, new RuntimeScalar(packageName));
            RuntimeArray.push(callArgs, codeRef);
            for (String attr : nonBuiltinAttrs) {
                RuntimeArray.push(callArgs, new RuntimeScalar(attr));
            }

            // Push caller frames so that Attribute::Handlers can find the source file/line
            // via `caller 2`. Frame 0 = the MODIFY handler, frame 1 = attributes dispatch,
            // frame 2 = the original source location where the attribute was declared.
            ErrorMessageUtil.SourceLocation sourceLocation = parser.ctx.errorUtil != null
                    ? parser.ctx.errorUtil.getSourceLocationAccurate(declTokenIndex)
                    : new ErrorMessageUtil.SourceLocation(parser.ctx.compilerOptions.fileName, 0);
            String fileName = sourceLocation.fileName();
            int lineNum = sourceLocation.lineNumber();
            CallerStack.push(packageName, fileName, lineNum);
            CallerStack.push("attributes", fileName, lineNum);
            RuntimeCode.pushSyntheticCallerFrame(packageName, fileName, lineNum,
                    "(attribute declaration)");
            try {
                RuntimeList result = RuntimeCode.apply(method, callArgs, RuntimeContextType.LIST);

                // If MODIFY_CODE_ATTRIBUTES returns any values, they are unrecognized attributes
                RuntimeArray resultArray = result.getArrayOfAlias();
                if (resultArray.size() > 0) {
                    throwInvalidAttributeError("CODE", resultArray, parser);
                }
            } finally {
                RuntimeCode.popSyntheticCallerFrame();
                CallerStack.pop();
                CallerStack.pop();
            }
        } else {
            // No MODIFY_CODE_ATTRIBUTES handler — all non-built-in attributes are invalid
            throwInvalidAttributeError("CODE", nonBuiltinAttrs, parser);
        }
    }

    static void throwInvalidAttributeError(String type, RuntimeArray attrs, Parser parser) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < attrs.size(); i++) {
            if (i > 0) sb.append(" : ");
            sb.append(attrs.get(i).toString());
        }
        String attrMsg = "Invalid " + type + " attribute" + (attrs.size() > 1 ? "s" : "") + ": " + sb;
        if (!type.equals("CODE")) {
            // Variable attributes (SCALAR, ARRAY, HASH) use Perl's "use attributes" style error format:
            // "Invalid TYPE attribute: Name at FILE line LINE.\nBEGIN failed--compilation aborted at FILE line LINE.\n"
            String loc = parser.ctx.errorUtil.warningLocation(parser.tokenIndex);
            throw new PerlCompilerException(attrMsg + loc + ".\nBEGIN failed--compilation aborted" + loc + ".\n");
        }
        throw new PerlCompilerException(parser.tokenIndex, attrMsg, parser.ctx.errorUtil);
    }

    static void throwInvalidAttributeError(String type, List<String> attrs, Parser parser) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < attrs.size(); i++) {
            if (i > 0) sb.append(" : ");
            sb.append(attrs.get(i));
        }
        String attrMsg = "Invalid " + type + " attribute" + (attrs.size() > 1 ? "s" : "") + ": " + sb;
        if (!type.equals("CODE")) {
            // Variable attributes (SCALAR, ARRAY, HASH) use Perl's "use attributes" style error format
            String loc = parser.ctx.errorUtil.warningLocation(parser.tokenIndex);
            throw new PerlCompilerException(attrMsg + loc + ".\nBEGIN failed--compilation aborted" + loc + ".\n");
        }
        throw new PerlCompilerException(parser.tokenIndex, attrMsg, parser.ctx.errorUtil);
    }

    private static int lastBodyTokenIndex(
            List<LexerToken> tokens, BlockNode block, int closingBraceIndex) {
        if (block.elements == null || block.elements.isEmpty()) return -1;
        for (int i = closingBraceIndex - 1; i >= 0; i--) {
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.WHITESPACE
                    || token.type == LexerTokenType.NEWLINE
                    || ";".equals(token.text)) {
                continue;
            }
            if ("#".equals(token.text)) {
                while (i >= 0 && tokens.get(i).type != LexerTokenType.NEWLINE) i--;
                continue;
            }
            return i;
        }
        return -1;
    }

    private static SubroutineNode handleAnonSub(Parser parser, String subName, String prototype,
            List<String> attributes, BlockNode block, int currentIndex, int sourceEndTokenIndex,
            int sourceFinalBodyTokenIndex) {
        // Now we check if the next token is one of the illegal characters that cannot follow a subroutine.
        // These are '(', '{', and '['. If any of these follow, we throw a syntax error.
        LexerToken token = peek(parser);
        if (token.text.equals("(") || token.text.equals("{") || token.text.equals("[")) {
            // Throw an exception indicating a syntax error.
            throw new PerlCompilerException(parser.tokenIndex, "Syntax error", parser.ctx.errorUtil);
        }
        // Perl creates anonymous CVs during compilation and dispatches their
        // attributes immediately, in source order relative to named subs.  Keep
        // a compile-time CODE placeholder on the AST; the JVM/interpreter
        // compiler attaches the executable body to it later.
        SubroutineNode node =
                new SubroutineNode(subName, prototype, attributes, block, false, currentIndex,
                        sourceEndTokenIndex, sourceFinalBodyTokenIndex);
        Set<String> capturedNames = new HashSet<>();
        Set<String> declared = new HashSet<>();
        block.accept(new VariableCollectorVisitor(capturedNames, declared));
        capturedNames.removeAll(declared);
        Parser.LexicalSubWarningFrame owner = parser.enclosingAnonymousClosureFrame();
        boolean priorCapture = parser.hasPriorAnonymousClosureCapture(owner, capturedNames);
        // An anonymous no-argument subroutine whose body is a literal (or an
        // optimized `0; literal`) is a constant CV in Perl.  A lexical read
        // has the same property only until another closure has captured that
        // lexical in the same enclosing scope.
        if (isConstantCvBody(prototype, block)) {
            node.setAnnotation("lexicalLiteralConstantCv", true);
        }
        boolean simpleLexical = isSimpleLexicalConstantBody(parser, prototype, block);
        boolean optimizedLexical = simpleLexical && block.elements.size() == 2;
        // currentIndex is a source offset whereas parser.tokenIndex indexes the
        // lexer stream.  Use the latter for the lexical-block token scan.
        boolean unsafeLexical = simpleLexical
                && lexicalConstantCvMustFail(parser, parser.tokenIndex, capturedNames);
        boolean refaliasLexical = simpleLexical
                && (lexicalConstantCvIsRefalias(parser, parser.tokenIndex, capturedNames)
                || (capturedNames.size() == 1 && parser.hasRefaliasLexical(owner,
                capturedNames.iterator().next())));
        int enclosingBlockStart = enclosingBlockStart(parser, parser.tokenIndex);
        boolean priorMutation = isBeginBlock(parser, enclosingBlockStart)
                && parser.hasPriorLexicalMutationBefore(capturedNames, enclosingBlockStart);
        String capturedName = capturedNames.size() == 1 ? capturedNames.iterator().next() : null;
        SymbolTable.SymbolEntry capturedLexical = simpleLexical && capturedName != null
                ? parser.ctx.symbolTable.getSymbolEntry(capturedName) : null;
        if (simpleLexical && !priorCapture && !priorMutation && !refaliasLexical
                && !parser.hasDeferredPhaserCapture(capturedLexical)
                && !(optimizedLexical && unsafeLexical)) {
            node.setAnnotation("simpleLexicalConstantCandidate", true);
            if (optimizedLexical) {
                node.setAnnotation("optimizedLexicalConstantCandidate", true);
            }
            node.setAnnotation("simpleLexicalConstantCaptures", Set.copyOf(capturedNames));
            if (capturedName != null) {
                parser.noteLexicalConstantCandidate(owner, capturedName, node);
                parser.notePhaserLexicalConstantCandidate(capturedLexical, node);
            }
            if (unsafeLexical) {
                node.setAnnotation("deferredConstantCvError",
                        "Constants from lexical variables potentially modified elsewhere are no longer permitted");
            }
            if (parser.parsingDynamicGlobAssignmentRhs) {
                node.setAnnotation("dynamicGlobAssignment", true);
            }
        }
        parser.noteAnonymousClosureCaptures(owner, capturedNames);
        if (attributes != null && hasNonBuiltinCodeAttribute(attributes)) {
            RuntimeCode placeholder = new RuntimeCode(prototype, new ArrayList<>(attributes));
            placeholder.packageName = parser.ctx.symbolTable.getCurrentPackage();
            placeholder.definitionPending = true;
            placeholder.attributesDispatchedAtCompileTime = true;
            if (parser.ctx.errorUtil != null) {
                var loc = parser.ctx.errorUtil.getSourceLocationAccurate(currentIndex);
                placeholder.cvStartFile = loc.fileName();
                placeholder.cvStartLine = loc.lineNumber();
            }
            RuntimeScalar codeRef = new RuntimeScalar(placeholder);
            placeholder.__SUB__ = codeRef;
            callModifyCodeAttributes(
                    placeholder.packageName, codeRef, attributes, parser, currentIndex);
            node.setAnnotation("compileTimeAttributeCodeRef", codeRef);
        }
        return node;
    }

    /**
     * Perl rejects the historic lexical-constant optimization when a lexical
     * can subsequently be changed in the same lexical block.  The parser has
     * the complete token stream here, while the enclosing anonymous CV is
     * still being parsed, so retain the diagnostic on the inner CV and raise
     * it when that CV is created at runtime (rather than while compiling).
     */
    private static boolean lexicalConstantCvMustFail(Parser parser, int afterSub,
            Set<String> captures) {
        if (captures.size() != 1) return false;
        String captured = captures.iterator().next();
        int blockStart = enclosingBlockStart(parser, afterSub);
        int blockEnd = matchingBlockEnd(parser, blockStart);
        if (blockStart < 0 || blockEnd < afterSub) return false;

        // A refalias declaration makes a later mutation observable through a
        // different name; it must never be treated as a frozen lexical CV.
        if (containsRefaliasDeclaration(parser, blockStart + 1, afterSub, captured)) return true;
        // state $x++ has already made the cell mutable before the CV exists.
        if (containsModification(parser, blockStart + 1, afterSub, captured)) return true;

        for (int i = afterSub; i < blockEnd; i++) {
            if (isCommentStart(parser, i)) {
                i = skipCommentLine(parser, i, blockEnd);
                continue;
            }
            String text = parser.tokens.get(i).text;
            // BEGIN-time metaprogramming such as Moo's named constant-sub
            // installation cannot subsequently mutate the closed-over cell.
            // Elsewhere an eval/ee may compile code which does, so retain
            // Perl's conservative diagnostic.
            if (!isBeginBlock(parser, blockStart)
                    && ("eval".equals(text) || "evalbytes".equals(text) || "ee".equals(text))) return true;
        }
        return containsModification(parser, afterSub, blockEnd, captured);
    }

    private static boolean isBeginBlock(Parser parser, int blockStart) {
        int previous = blockStart - 1;
        while (previous >= 0 && (parser.tokens.get(previous).type == LexerTokenType.WHITESPACE
                || parser.tokens.get(previous).type == LexerTokenType.NEWLINE)) {
            previous--;
        }
        return previous >= 0 && "BEGIN".equals(parser.tokens.get(previous).text);
    }

    private static boolean lexicalConstantCvIsRefalias(Parser parser, int afterSub,
            Set<String> captures) {
        if (captures.size() != 1) return false;
        int blockStart = enclosingBlockStart(parser, afterSub);
        return blockStart >= 0 && containsRefaliasDeclaration(parser, blockStart + 1, afterSub,
                captures.iterator().next());
    }

    private static int enclosingBlockStart(Parser parser, int before) {
        int depth = 0;
        for (int i = before - 1; i >= 0; i--) {
            String text = parser.tokens.get(i).text;
            if ("}".equals(text)) depth++;
            else if ("{".equals(text) && depth-- == 0) return i;
        }
        return -1;
    }

    private static int matchingBlockEnd(Parser parser, int start) {
        if (start < 0) return -1;
        int depth = 0;
        for (int i = start; i < parser.tokens.size(); i++) {
            if (isCommentStart(parser, i)) {
                i = skipCommentLine(parser, i, parser.tokens.size());
                continue;
            }
            String text = parser.tokens.get(i).text;
            if ("{".equals(text)) depth++;
            else if ("}".equals(text) && --depth == 0) return i;
        }
        return -1;
    }

    private static boolean containsRefaliasDeclaration(Parser parser, int from, int to,
            String captured) {
        for (int i = from; i < to; i++) {
            if (isCommentStart(parser, i)) {
                i = skipCommentLine(parser, i, to);
                continue;
            }
            if (!"\\".equals(parser.tokens.get(i).text)) continue;
            for (int j = i + 1; j < Math.min(to, i + 5); j++) {
                if ("my".equals(parser.tokens.get(j).text)
                        && variableAt(parser, j + 1, captured)) return true;
            }
        }
        return false;
    }

    private static boolean containsModification(Parser parser, int from, int to,
            String captured) {
        for (int i = from; i < to; i++) {
            if (isCommentStart(parser, i)) {
                i = skipCommentLine(parser, i, to);
                continue;
            }
            if (!variableAt(parser, i, captured)) continue;
            int next = i + variableTokenWidth(parser, i, captured);
            if (next < to) {
                String op = parser.tokens.get(next).text;
                // The declaration initializer creates the captured lexical;
                // it does not make an otherwise constant CV mutable.  This is
                // the shape used by Moo's BEGIN-time constant closures.
                if (op.equals("=") && isLexicalInitializer(parser, i)) continue;
                if (op.equals("=") || op.equals("++") || op.equals("--") || op.endsWith("=")) return true;
            }
            if (i > from && (parser.tokens.get(i - 1).text.equals("++")
                    || parser.tokens.get(i - 1).text.equals("--"))) return true;
        }
        return false;
    }

    /**
     * The lexer retains comments as ordinary tokens. Safety scans over source
     * ranges must ignore the rest of a line after Perl's comment marker, or
     * commented-out code (such as a historical eval fallback) can make a
     * constant lexical CV appear unsafe.
     */
    private static boolean isCommentStart(Parser parser, int index) {
        return index >= 0 && index < parser.tokens.size()
                && parser.tokens.get(index).type == LexerTokenType.OPERATOR
                && "#".equals(parser.tokens.get(index).text);
    }

    /** Return the last token in a comment line so a for-loop advances to newline. */
    private static int skipCommentLine(Parser parser, int start, int limit) {
        int i = start + 1;
        while (i < limit && !isCommentLineEnd(parser.tokens.get(i))) {
            i++;
        }
        return i - 1;
    }

    private static boolean isLexicalInitializer(Parser parser, int variableIndex) {
        int declarationIndex = variableIndex - 1;
        while (declarationIndex >= 0
                && (parser.tokens.get(declarationIndex).type == LexerTokenType.WHITESPACE
                || parser.tokens.get(declarationIndex).type == LexerTokenType.NEWLINE)) {
            declarationIndex--;
        }
        if (declarationIndex < 0) return false;
        String declaration = parser.tokens.get(declarationIndex).text;
        return "my".equals(declaration) || "state".equals(declaration);
    }

    private static boolean isCommentLineEnd(LexerToken token) {
        return token.type == LexerTokenType.NEWLINE && "\n".equals(token.text);
    }

    private static boolean variableAt(Parser parser, int index, String captured) {
        if (index >= parser.tokens.size()) return false;
        if (captured.equals(parser.tokens.get(index).text)) return true;
        return captured.length() > 1 && "$".equals(parser.tokens.get(index).text)
                && index + 1 < parser.tokens.size()
                && captured.substring(1).equals(parser.tokens.get(index + 1).text);
    }

    private static int variableTokenWidth(Parser parser, int index, String captured) {
        return captured.equals(parser.tokens.get(index).text) ? 1 : 2;
    }

    private static boolean hasNonBuiltinCodeAttribute(List<String> attributes) {
        java.util.Set<String> builtinAttrs =
                java.util.Set.of("lvalue", "method", "const");
        for (String attr : attributes) {
            String name = attr.startsWith("-") ? attr.substring(1) : attr;
            int parenIdx = name.indexOf('(');
            String baseName = parenIdx >= 0 ? name.substring(0, parenIdx) : name;
            if (!builtinAttrs.contains(baseName) && !baseName.equals("prototype")) {
                return true;
            }
        }
        return false;
    }

    /** Perl ignores whitespace when comparing subroutine prototypes. */
    private static boolean prototypesMatch(String oldPrototype, String newPrototype) {
        if (oldPrototype == null || newPrototype == null) {
            return oldPrototype == newPrototype;
        }
        return oldPrototype.replaceAll("\\s+", "")
                .equals(newPrototype.replaceAll("\\s+", ""));
    }

    private static boolean hasMalformedUnderscorePrototype(String prototype) {
        if (prototype == null) {
            return false;
        }
        // Whitespace is not part of a prototype's shape: `( _ ; $ )` is `_;$`.
        String shape = prototype.replaceAll("\\s+", "");
        int underscore = shape.indexOf('_');
        if (underscore < 0 || underscore + 1 == shape.length()) {
            return false;
        }
        // `_@` and `_%` are valid list prototypes.  An underscore may also
        // be followed by `;`; every other continuation is malformed.
        char following = shape.charAt(underscore + 1);
        return following != ';' && following != '@' && following != '%';
    }

    /**
     * Validates prototype characters and emits the same diagnostic sequence as
     * Function::Parameters for malformed escapes, list markers, and character classes.
     *
     * @param parser The parser (for location info)
     * @param proto  The prototype string to validate
     * @param subDisplayName The sub name for the warning message (may be null)
     */
    static void emitIllegalProtoWarning(Parser parser, String proto, String subDisplayName) {
        if (proto == null || proto.isEmpty()) return;
        String name = subDisplayName != null ? subDisplayName : "?";
        String shape = proto.replaceAll("\\s+", "");
        boolean hasIllegalCharacter = !shape.matches("[$@%*;\\[\\]&\\\\_+]*");
        boolean warnedAfterAt = false;
        for (int i = 0; i < shape.length(); i++) {
            if (shape.charAt(i) == '\\' && i + 1 < shape.length()) {
                if (shape.charAt(i + 1) == '[') {
                    int closingBracket = shape.indexOf(']', i + 2);
                    if (closingBracket >= 0) i = closingBracket;
                    else i++;
                } else {
                    i++;
                }
                continue;
            }
            if (shape.charAt(i) != '@') continue;
            if (i + 1 < shape.length()) {
                warnIllegalProto(parser, "Prototype after '@' for " + name + " : " + proto);
                warnedAfterAt = true;
                break;
            }
        }
        if (!warnedAfterAt && hasMalformedUnderscoreForWarning(shape)) {
            if (hasIllegalCharacter) {
                warnIllegalProto(parser,
                        "Illegal character in prototype for " + name + " : " + proto);
            }
            warnMalformedUnderscorePrototype(parser, shape, proto, name);
            return;
        }
        if (hasIllegalCharacter) {
            warnIllegalProto(parser, "Illegal character in prototype for " + name + " : " + proto);
            return;
        }
        if (warnedAfterAt) return;
        for (int i = 0; i < shape.length(); i++) {
            switch (shape.charAt(i)) {
                case '_':
                    if (i + 1 < shape.length() && ";@%".indexOf(shape.charAt(i + 1)) < 0) {
                        warnIllegalProto(parser,
                                "Illegal character after '_' in prototype for " + name + " : "
                                        + proto);
                        return;
                    }
                    break;
                case '@':
                case '%':
                    if (i + 1 < shape.length()) {
                        warnIllegalProto(parser, "Prototype after '" + shape.charAt(i) + "' for "
                                + name + ": " + shape.substring(i + 1));
                        return;
                    }
                    break;
                case '\\':
                    i++;
                    if (i < shape.length() && "$@%&*".indexOf(shape.charAt(i)) >= 0) break;
                    if (i < shape.length() && shape.charAt(i) == '[') {
                        i++;
                        int firstClassCharacter = i;
                        while (i < shape.length() && shape.charAt(i) != ']'
                                && "$@%&*".indexOf(shape.charAt(i)) >= 0) {
                            i++;
                        }
                        if (i < shape.length() && shape.charAt(i) == ']'
                                && i > firstClassCharacter) break;
                    }
                    warnIllegalProto(parser, "Illegal character after '\\' in prototype for "
                            + name + " : " + shape.substring(Math.min(i, shape.length())));
                    return;
                case '$':
                case '*':
                case '&':
                case ';':
                case '+':
                    break;
                default:
                    warnIllegalProto(parser, "Illegal character in prototype for " + name + " : "
                            + shape.substring(i));
                    if (shape.indexOf('[') >= 0
                            && shape.indexOf(']', shape.indexOf('[') + 1) < 0) {
                        warnIllegalProto(parser,
                                "Missing ']' in prototype for " + name + " : " + proto);
                    }
                    return;
            }
        }
    }

    private static void warnMalformedUnderscorePrototype(
            Parser parser, String shape, String proto, String name) {
        if (hasMalformedUnderscoreForWarning(shape)) {
            warnIllegalProto(parser,
                    "Illegal character after '_' in prototype for " + name + " : " + proto);
        }
    }

    private static boolean hasMalformedUnderscoreForWarning(String shape) {
        for (int i = 0; i + 1 < shape.length(); i++) {
            if (shape.charAt(i) == '\\') {
                if (shape.charAt(i + 1) == '[') {
                    int closingBracket = shape.indexOf(']', i + 2);
                    i = closingBracket >= 0 ? closingBracket : i + 1;
                } else {
                    i++;
                }
                continue;
            }
            if (shape.charAt(i) == '_' && ";@%".indexOf(shape.charAt(i + 1)) < 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Emits an "illegalproto" diagnostic under the lexical warning state of the
     * code being compiled, so an eval STRING's own {@code use warnings} or
     * {@code no warnings} decides it rather than the running caller's bits.
     * Honors FATAL warnings for the category.
     */
    private static void warnIllegalProto(Parser parser, String message) {
        ScopedSymbolTable symbols = parser.ctx.symbolTable;
        // The compile-time lexical state is authoritative. The category's
        // bit position in ScopedSymbolTable is not the one used by the
        // bits string, so consult the bits string for the category itself.
        // With no lexical warnings in scope, Perl falls back to $^W (-w).
        Set<String> disabled = symbols.getDisabledWarningCategories();
        boolean standardWarnings = symbols.warningFlagsStack.peek().isEmpty() && disabled.isEmpty();
        String bits = symbols.getWarningBitsString();
        if (!WarningFlags.areWarningsForcedOn()
                && (disabled.contains("all") || disabled.contains("illegalproto"))) {
            return;
        }
        boolean enabled = WarningFlags.areWarningsForcedOn()
                || (standardWarnings
                        ? WarningFlags.isGlobalWarningVariableEnabled()
                        : WarningFlags.isEnabledInBits(bits, "illegalproto"));
        if (WarningFlags.areWarningsForcedOff() || !enabled) return;
        RuntimeScalar text = new RuntimeScalar(message);
        RuntimeScalar location = new RuntimeScalar(
                parser.ctx.errorUtil.warningLocation(parser.tokenIndex));
        if (!standardWarnings && WarningFlags.isFatalInBits(bits, "illegalproto")) {
            WarnDie.die(text, location);
        } else {
            WarnDie.warn(text, location);
        }
    }

    private static boolean hasKeyValueSliceResult(Node block) {
        if (!(block instanceof BlockNode body) || body.elements == null || body.elements.isEmpty()) {
            return false;
        }
        Node result = body.elements.getLast();
        while (result instanceof ListNode list && list.elements.size() == 1) {
            result = list.elements.getFirst();
        }
        return result instanceof BinaryOperatorNode access
                && (access.operator.equals("{") || access.operator.equals("["))
                && access.left instanceof OperatorNode sigil
                && sigil.operator.equals("%");
    }

    private static boolean hasIndexValueArraySliceResult(Node block) {
        if (!(block instanceof BlockNode body) || body.elements == null || body.elements.isEmpty()) return false;
        Node result = body.elements.getLast();
        while (result instanceof ListNode list && list.elements.size() == 1) result = list.elements.getFirst();
        return result instanceof BinaryOperatorNode access && access.operator.equals("[")
                && access.left instanceof OperatorNode sigil && sigil.operator.equals("%");
    }

    /**
     * Checks if a token text is a statement modifier keyword.
     * These keywords cannot start an indirect method call, so a lexical sub
     * followed by one of these should be treated as a function call.
     */
    private static boolean isStatementModifierKeyword(String text) {
        return switch (text) {
            case "if", "unless", "while", "until", "for", "foreach", "when" -> true;
            default -> false;
        };
    }

    private static boolean isDirectBarewordArgumentBoundary(LexerToken token) {
        return token.text.equals(",")
                || token.text.equals("=>")
                || token.text.equals(";")
                || token.text.equals(")")
                || token.text.equals("}")
                || token.text.equals("]")
                || token.type == LexerTokenType.EOF;
    }

    /**
     * A prefix ampersand followed by a qualified sub name starts an ordinary
     * indirect-constructor argument, even though {@code &} is also an infix
     * operator.  Preserve this form for source such as
     * {@code new HTTP::Response &HTTP::Status::RC_BAD_REQUEST, ...}.
     */
    private static boolean isQualifiedConstantArgument(Parser parser) {
        int index = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        if (index >= parser.tokens.size() || !"&".equals(parser.tokens.get(index).text)) {
            return false;
        }
        index = Whitespace.skipWhitespace(parser, index + 1, parser.tokens);
        if (index >= parser.tokens.size()
                || parser.tokens.get(index).type != LexerTokenType.IDENTIFIER) {
            return false;
        }
        boolean qualified = false;
        index++;
        while (index < parser.tokens.size()) {
            index = Whitespace.skipWhitespace(parser, index, parser.tokens);
            if (index >= parser.tokens.size() || !"::".equals(parser.tokens.get(index).text)) {
                break;
            }
            qualified = true;
            index = Whitespace.skipWhitespace(parser, index + 1, parser.tokens);
            if (index >= parser.tokens.size()
                    || parser.tokens.get(index).type != LexerTokenType.IDENTIFIER) {
                return false;
            }
            index++;
        }
        return qualified;
    }
}
