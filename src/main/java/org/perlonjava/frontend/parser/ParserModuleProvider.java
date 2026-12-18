package org.perlonjava.frontend.parser;

import org.perlonjava.runtime.runtimetypes.RuntimeList;

/** ServiceLoader entry point for Java-hosted parser keyword module providers. */
public interface ParserModuleProvider {
    /** Perl module name handled by this provider. */
    String moduleName();

    /** Apply this module's lexical parser registration or removal. */
    void apply(Parser parser, boolean enabled, RuntimeList arguments);
}
