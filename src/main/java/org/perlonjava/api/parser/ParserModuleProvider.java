package org.perlonjava.api.parser;

import java.util.List;

/**
 * Stable Java service-provider entry point for compile-time parser extensions.
 *
 * <p>Register implementations with
 * {@code META-INF/services/org.perlonjava.api.parser.ParserModuleProvider}.
 * Providers are called while the named Perl module is compiled and must apply
 * registrations only through the supplied lexical context.</p>
 */
public interface ParserModuleProvider {
    /** Version of the provider and parse-context contract. */
    String API_VERSION = "1";

    /** Perl module name handled by this provider. */
    String moduleName();

    /** Apply this module's lexical keyword registration or removal. */
    void apply(ParserExtensionContext context, boolean enabled, List<String> arguments);
}
