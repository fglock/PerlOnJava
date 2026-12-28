package org.perlonjava.runtime.perlmodule;

import io.netty.handler.ssl.CipherSuiteConverter;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class TlsOptions {
    private TlsOptions() {
    }

    static void apply(SSLParameters params, String version, String cipherList) throws SSLException {
        if (version != null) {
            params.setProtocols(protocols(params.getProtocols(), version));
        }
        if (cipherList != null) {
            params.setCipherSuites(cipherSuites(params.getCipherSuites(), cipherList));
        }
    }

    private static String[] protocols(String[] current, String specification) throws SSLException {
        Set<String> enabled = new LinkedHashSet<>(Arrays.asList(current));
        Set<String> excluded = new LinkedHashSet<>();
        String requested = null;
        for (String token : specification.split(":", -1)) {
            String entry = token.trim();
            boolean exclusion = entry.startsWith("!");
            String protocol = protocolName(exclusion ? entry.substring(1) : entry);
            if (exclusion) {
                excluded.add(protocol);
            } else if (requested == null || requested.equals(protocol)) {
                requested = protocol;
            } else {
                throw new SSLException("Cannot select multiple SSL_version protocols");
            }
        }
        if (requested != null && !requested.equals("SSLv23")) {
            enabled.retainAll(Set.of(requested));
        }
        enabled.removeAll(excluded);
        if (enabled.isEmpty()) {
            throw new SSLException("SSL_version selects no enabled TLS protocol: " + specification);
        }
        return enabled.toArray(String[]::new);
    }

    private static String protocolName(String protocol) throws SSLException {
        return switch (protocol.toUpperCase(Locale.ROOT)) {
            case "SSLV2" -> "SSLv2";
            case "SSLV3" -> "SSLv3";
            case "SSLV23", "SSLV2/3" -> "SSLv23";
            case "TLSV1" -> "TLSv1";
            case "TLSV1_1", "TLSV11", "TLSV1.1" -> "TLSv1.1";
            case "TLSV1_2", "TLSV12", "TLSV1.2" -> "TLSv1.2";
            case "TLSV1_3", "TLSV13", "TLSV1.3" -> "TLSv1.3";
            default -> throw new SSLException("Invalid SSL_version: " + protocol);
        };
    }

    private static String[] cipherSuites(String[] current, String specification) throws SSLException {
        List<String> olderSuites = new ArrayList<>();
        List<String> tls13Suites = new ArrayList<>();
        for (String suite : current) {
            // SSL_cipher_list is independent of the TLS 1.3 cipher suite list.
            if (suite.startsWith("TLS_AES_") || suite.equals("TLS_CHACHA20_POLY1305_SHA256")) {
                tls13Suites.add(suite);
            } else if (!suite.endsWith("_SCSV")) {
                olderSuites.add(suite);
            }
        }

        Set<String> selected = new LinkedHashSet<>();
        Set<String> excluded = new LinkedHashSet<>();
        for (String entry : specification.split("[:\\s,]+")) {
            if (entry.isEmpty()) {
                continue;
            }
            char operator = entry.charAt(0);
            boolean modifies = operator == '!' || operator == '-' || operator == '+';
            String selector = modifies ? entry.substring(1) : entry;
            List<String> matches = cipherSelector(selector, olderSuites, modifies);
            if (operator == '!') {
                excluded.addAll(matches);
                selected.removeAll(matches);
            } else if (operator == '-') {
                selected.removeAll(matches);
            } else if (operator == '+') {
                List<String> moved = selected.stream().filter(matches::contains).toList();
                selected.removeAll(moved);
                selected.addAll(moved);
            } else {
                for (String match : matches) {
                    if (!excluded.contains(match)) {
                        selected.add(match);
                    }
                }
            }
        }
        if (selected.isEmpty()) {
            throw new SSLException("SSL cipher list selects no enabled cipher suites: " + specification);
        }
        tls13Suites.addAll(selected);
        return tls13Suites.toArray(String[]::new);
    }

    private static List<String> cipherSelector(String selector, List<String> enabled, boolean modifies)
            throws SSLException {
        if (selector.equals("ALL") || selector.equals("DEFAULT")) {
            // Both names are restricted to the suites already enabled by JSSE.
            return enabled;
        }
        if (!selector.matches("[A-Za-z0-9_-]+")) {
            throw new SSLException("Unsupported SSL cipher list selector: " + selector);
        }
        String javaName = selector.startsWith("TLS_") ? selector : CipherSuiteConverter.toJava(selector, "TLS");
        if (javaName == null && modifies) {
            throw new SSLException("Unsupported SSL cipher list selector: " + selector);
        }
        return enabled.contains(javaName) ? List.of(javaName) : List.of();
    }
}
