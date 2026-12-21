package org.perlonjava.frontend.analysis;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.PerlRuntimeTestBase;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.backend.jvm.JavaClassInfo;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.parser.Parser;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;

@Tag("unit")
class IntegerOnlyLexicalDereferenceTest extends PerlRuntimeTestBase {
    @Test
    void referenceUsedAsHashDereferenceBaseIsNotIntegerOnly() throws Exception {
        String source = "my ($related, $inflated); "
                + "my $key = 'child'; my $value = { value => 1 }; "
                + "$related->{$key} = $value; $related;";
        CompilerOptions options = new CompilerOptions();
        options.fileName = "integer_only_hash_dereference.t";
        options.code = source;
        EmitterContext context = new EmitterContext(new JavaClassInfo(),
                new ScopedSymbolTable(), null, null, RuntimeContextType.VOID, true,
                new ErrorMessageUtil(options.fileName, List.of()), options, new RuntimeArray());
        Node root = new Parser(context, new Lexer(source).tokenize()).parse();

        Set<String> integerOnlyNames = IntegerOnlyLexicalAnalysis.annotate(root);

        assertFalse(integerOnlyNames.contains("related"));
    }
}
