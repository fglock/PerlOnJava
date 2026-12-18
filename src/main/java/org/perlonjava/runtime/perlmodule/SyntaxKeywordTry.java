package org.perlonjava.runtime.perlmodule;

import org.perlonjava.frontend.parser.ParserExtensionRegistry;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

/** Runtime bridge for dynamic Syntax::Keyword::Try imports during BEGIN. */
public final class SyntaxKeywordTry extends PerlModuleBase {
    public SyntaxKeywordTry() {
        super("Syntax::Keyword::Try", false);
    }

    public static void initialize() {
        SyntaxKeywordTry module = new SyntaxKeywordTry();
        try {
            module.registerMethod("register_parser_keywords", "registerParserKeywords", "@");
            module.registerMethod("unregister_parser_keywords", "unregisterParserKeywords", "@");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing Syntax::Keyword::Try runtime bridge", e);
        }
    }

    public static RuntimeList registerParserKeywords(RuntimeArray args, int context) {
        ParserExtensionRegistry.applyDynamicSyntaxKeywordTryImport(true, args.getList());
        return new RuntimeScalar().getList();
    }

    public static RuntimeList unregisterParserKeywords(RuntimeArray args, int context) {
        ParserExtensionRegistry.applyDynamicSyntaxKeywordTryImport(false, args.getList());
        return new RuntimeScalar().getList();
    }
}
