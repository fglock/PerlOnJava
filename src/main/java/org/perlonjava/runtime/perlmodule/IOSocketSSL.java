package org.perlonjava.runtime.perlmodule;

import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.CipherSuiteConverter;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.perlonjava.runtime.io.SocketIO;
import org.perlonjava.runtime.runtimetypes.*;

import javax.net.ssl.*;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Java XS backend for IO::Socket::SSL.
 * Provides SSL/TLS socket upgrade using javax.net.ssl.
 * <p>
 * The Perl-side IO/Socket/SSL.pm inherits from IO::Socket::IP for TCP,
 * then calls _start_ssl() to upgrade the connection to TLS.
 */
public class IOSocketSSL extends PerlModuleBase {

    public IOSocketSSL() {
        super("IO::Socket::SSL", false);
    }

    public static void initialize() {
        IOSocketSSL mod = new IOSocketSSL();

        try {
            mod.registerMethod("_start_ssl", null);
            mod.registerMethod("_init_ssl_engine", null);
            mod.registerMethod("_continue_ssl_engine", null);
            mod.registerMethod("_is_nonblocking", null);
            mod.registerMethod("_get_cipher", null);
            mod.registerMethod("_get_sslversion", null);
            mod.registerMethod("_peer_certificate_subject", null);
            mod.registerMethod("_peer_certificate_issuer", null);
            mod.registerMethod("_peer_certificate", null);
            mod.registerMethod("_stop_ssl", null);
            mod.registerMethod("_is_ssl", null);
            mod.registerMethod("_pending", null);
            mod.registerMethod("alpn_selected", null);
            mod.registerMethod("get_servername", null);
            mod.registerMethod("can_client_sni", "");
            mod.registerMethod("can_server_sni", "");
            mod.registerMethod("can_alpn", "");
            mod.registerMethod("can_npn", "");
            mod.registerMethod("can_ecdh", "");
            mod.registerMethod("can_ipv6", "");
            mod.registerMethod("can_ocsp", "");
            mod.registerMethod("can_ticket_keycb", "");
            mod.registerMethod("can_multi_cert", "");
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing IOSocketSSL method: " + e.getMessage());
        }
    }

    /**
     * _start_ssl($glob, $host, $port, $verify_mode, $ssl_ca_file, $ssl_ca_path, $version, $ciphers, $alpn)
     * Upgrades an existing connected socket to SSL/TLS.
     * Returns 1 on success, sets $SSL_ERROR and returns 0 on failure.
     */
    public static RuntimeList _start_ssl(RuntimeArray args, int ctx) {
        try {
            RuntimeScalar selfScalar = args.get(0);
            String host = args.size() > 1 ? args.get(1).toString() : "";
            int port = args.size() > 2 ? args.get(2).getInt() : 443;
            int verifyMode = args.size() > 3 ? args.get(3).getInt() : 1; // VERIFY_PEER
            String caFile = args.size() > 4 && args.get(4).getDefinedBoolean() ? args.get(4).toString() : null;
            String caPath = args.size() > 5 && args.get(5).getDefinedBoolean() ? args.get(5).toString() : null;
            String version = args.size() > 6 ? optionalString(args.get(6)) : null;
            String cipherList = args.size() > 7 ? optionalString(args.get(7)) : null;
            String[] alpn = args.size() > 8 ? applicationProtocols(args.get(8)) : new String[0];

            // Get the SocketIO from the glob
            SocketIO socketIO = getSocketIO(selfScalar);
            if (socketIO == null) {
                SocketIO.setFatalTlsError("No socket available for SSL upgrade");
                return new RuntimeScalar(0).getList();
            }

            // Build SSLContext
            SSLContext sslContext;
            if (verifyMode == 0) {
                // No verification — trust all certificates
                sslContext = createInsecureSSLContext();
            } else if (caFile != null || caPath != null) {
                // Custom CA trust store
                sslContext = createCustomSSLContext(caFile, caPath, false);
            } else {
                // Combine OS CA roots with the JVM roots used by HTTP::Tiny.
                sslContext = createDefaultVerifiedSSLContext();
            }

            // Perform the SSL upgrade
            // When verify_mode=0, we need to skip hostname verification,
            // so we do the upgrade inline instead of using upgradeToSSL's defaults.
            java.net.Socket rawSocket = socketIO.getSocket();
            SSLSocketFactory factory = sslContext.getSocketFactory();
            SSLSocket sslSocket = (SSLSocket) factory.createSocket(
                    rawSocket, host, port, true /* autoClose */);

            SSLParameters params = sslSocket.getSSLParameters();
            if (host != null && !host.isEmpty() && !host.matches("^[\\d.]+$") && !host.contains(":")) {
                params.setServerNames(java.util.List.of(new SNIHostName(host)));
            }
            if (verifyMode != 0) {
                params.setEndpointIdentificationAlgorithm("HTTPS");
            }
            TlsOptions.apply(params, version, cipherList);
            params.setApplicationProtocols(alpn);
            sslSocket.setSSLParameters(params);
            sslSocket.startHandshake();

            // Replace the socket inside SocketIO
            socketIO.replaceSocket(sslSocket);

            return new RuntimeScalar(1).getList();
        } catch (javax.net.ssl.SSLHandshakeException e) {
            SocketIO.setFatalTlsError(handshakeErrorMessage(e, e.getMessage()));
            return new RuntimeScalar(0).getList();
        } catch (Exception e) {
            SocketIO.setFatalTlsError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return new RuntimeScalar(0).getList();
        }
    }

    public static RuntimeList _is_nonblocking(RuntimeArray args, int ctx) {
        SocketIO socket = getSocketIO(args.get(0));
        return new RuntimeScalar(socket != null && !socket.isBlocking() ? 1 : 0).getList();
    }

    /**
     * Install an engine with the original TCP descriptor. Network operations
     * occur only on a subsequent handshake or application I/O call.
     */
    public static RuntimeList _init_ssl_engine(RuntimeArray args, int ctx) {
        try {
            SocketIO socket = getSocketIO(args.get(0));
            if (socket == null) {
                throw new SSLException("No socket available for SSL upgrade");
            }
            String host = args.get(1).toString();
            int port = args.get(2).getInt();
            int verifyMode = args.get(3).getInt();
            String caFile = optionalString(args.get(4));
            String caPath = optionalString(args.get(5));
            String sni = args.get(6).toString();
            boolean server = args.get(7).getBoolean();
            String cert = optionalString(args.get(8));
            String key = optionalString(args.get(9));
            String verifyScheme = args.get(10).toString();
            String version = optionalString(args.get(11));
            String cipherList = optionalString(args.get(12));
            RuntimeScalar honorCipherOrder = args.get(13);
            String[] alpn = applicationProtocols(args.get(14));
            if (key == null) {
                key = cert;
            }

            SSLEngine engine;
            if (server || cert != null) {
                SslContextBuilder builder;
                if (server) {
                    if (cert == null) {
                        throw new SSLException("TLS server requires SSL_cert_file and SSL_key_file");
                    }
                    builder = SslContextBuilder.forServer(new File(cert), new File(key));
                } else {
                    builder = SslContextBuilder.forClient().keyManager(new File(cert), new File(key));
                }
                builder.sslProvider(SslProvider.JDK);
                if (verifyMode == 0) {
                    builder.trustManager(TRUST_ALL);
                } else {
                    TrustManagerFactory trust = customTrust(caFile, caPath, true);
                    if (trust != null) {
                        builder.trustManager(trust);
                    }
                }
                var context = builder.build();
                engine = server ? context.newEngine(UnpooledByteBufAllocator.DEFAULT)
                        : context.newEngine(UnpooledByteBufAllocator.DEFAULT, host, port);
            } else {
                SSLContext context = verifyMode == 0 ? createInsecureSSLContext()
                        : createCustomSSLContext(caFile, caPath, true);
                engine = context.createSSLEngine(host, port);
            }
            engine.setUseClientMode(!server);
            SSLParameters params = engine.getSSLParameters();
            String separatePeerIdentity = null;
            boolean ipCommonName = false;
            if (server) {
                if ((verifyMode & 2) != 0) {
                    params.setNeedClientAuth(true);
                } else if ((verifyMode & 1) != 0) {
                    params.setWantClientAuth(true);
                }
            } else {
                if (!sni.isEmpty() && !sni.matches("^[\\d.]+$") && !sni.contains(":")) {
                    params.setServerNames(java.util.List.of(new SNIHostName(sni)));
                } else {
                    params.setServerNames(java.util.List.of());
                }
                boolean checkIdentity = verifyMode != 0 && !verifyScheme.equals("none");
                ipCommonName = checkIdentity && allowsIpCommonName(host, verifyScheme);
                // An empty string clears Netty's client-context default.
                // The Perl IP identity check runs after JSSE validates the chain.
                params.setEndpointIdentificationAlgorithm(checkIdentity && !ipCommonName ? "HTTPS" : "");
                if (ipCommonName || (checkIdentity && !params.getServerNames().isEmpty()
                        && !host.equalsIgnoreCase(sni))) {
                    separatePeerIdentity = host;
                }
            }
            TlsOptions.apply(params, version, cipherList);
            if (server && (cipherList != null || honorCipherOrder.getDefinedBoolean())) {
                params.setUseCipherSuitesOrder(!honorCipherOrder.getDefinedBoolean() || honorCipherOrder.getBoolean());
            }
            params.setApplicationProtocols(alpn);
            engine.setSSLParameters(params);
            if (server && alpn.length > 0) {
                Set<String> supported = new HashSet<>(Arrays.asList(alpn));
                // Perl's Net::SSLeay selector follows the client's offer order.
                engine.setHandshakeApplicationProtocolSelector((peer, offered) ->
                        offered.stream().filter(supported::contains).findFirst().orElse(""));
            }
            socket.installTls(engine, separatePeerIdentity, ipCommonName);
            return new RuntimeScalar(1).getList();
        } catch (Exception e) {
            SocketIO.setFatalTlsError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return new RuntimeScalar(0).getList();
        }
    }

    private static String[] applicationProtocols(RuntimeScalar option) throws SSLException {
        RuntimeScalar value = RuntimeScalar.dereferenceAndFetchOnce(option);
        if (!value.getDefinedBoolean()) {
            return new String[0];
        }
        if (!(value.value instanceof RuntimeArray protocols)) {
            throw new SSLException("SSL_alpn_protocols must be an array reference");
        }
        String[] result = new String[protocols.size()];
        for (int i = 0; i < result.length; i++) {
            RuntimeScalar protocol = RuntimeScalar.dereferenceAndFetchOnce(protocols.get(i));
            String name = protocol.toString();
            if (Utf8.isUtf8(protocol)) {
                name = new String(name.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
            }
            if (name.isEmpty() || name.length() > 255) {
                throw new SSLException("Each SSL_alpn_protocols identifier must contain one to 255 bytes");
            }
            result[i] = name;
        }
        return result;
    }

    private static boolean allowsIpCommonName(String host, String scheme) {
        if (!scheme.equals("default") && !scheme.equals("http") && !scheme.equals("www")) {
            return false;
        }
        try {
            InetAddress.ofLiteral(host);
            return scheme.equals("default") || !host.contains(":");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String handshakeErrorMessage(Throwable failure, String detail) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertPathBuilderException || cause instanceof CertPathValidatorException) {
                return "SSL handshake failed: certificate verify failed: " + detail;
            }
        }
        return "SSL handshake failed: " + detail;
    }

    public static RuntimeList _continue_ssl_engine(RuntimeArray args, int ctx) {
        try {
            SocketIO socket = getSocketIO(args.get(0));
            if (socket != null) {
                return new RuntimeScalar(socket.continueTls()).getList();
            }
            SocketIO.setFatalTlsError("No socket available for TLS handshake");
        } catch (Exception e) {
            SocketIO.setFatalTlsError(handshakeErrorMessage(e, e.toString()));
            RuntimeIO.handleIOException(e, "TLS handshake failed");
        }
        return new RuntimeScalar(0).getList();
    }

    private static String optionalString(RuntimeScalar value) {
        return value.getDefinedBoolean() && !value.toString().isEmpty() ? value.toString() : null;
    }

    /**
     * _get_cipher($glob)
     * Returns the SSL cipher suite name.
     */
    public static RuntimeList _get_cipher(RuntimeArray args, int ctx) {
        try {
            SocketIO socketIO = getSocketIO(args.get(0));
            SSLSession session = socketIO == null ? null : socketIO.tlsSession();
            if (session != null) {
                String suite = session.getCipherSuite();
                String openSslName = CipherSuiteConverter.toOpenSsl(suite, false);
                return new RuntimeScalar(openSslName == null ? suite : openSslName).getList();
            }
        } catch (Exception e) {
            // ignore
        }
        return new RuntimeScalar("").getList();
    }

    /**
     * _get_sslversion($glob)
     * Returns the TLS protocol version string (e.g., "TLSv1.3").
     */
    public static RuntimeList _get_sslversion(RuntimeArray args, int ctx) {
        try {
            SocketIO socketIO = getSocketIO(args.get(0));
            SSLSession session = socketIO == null ? null : socketIO.tlsSession();
            if (session != null) {
                return new RuntimeScalar(session.getProtocol()).getList();
            }
        } catch (Exception e) {
            // ignore
        }
        return new RuntimeScalar("").getList();
    }

    /**
     * _peer_certificate_subject($glob)
     * Returns the peer certificate subject name.
     */
    public static RuntimeList _peer_certificate_subject(RuntimeArray args, int ctx) {
        try {
            SocketIO socketIO = getSocketIO(args.get(0));
            SSLSession session = socketIO == null ? null : socketIO.tlsSession();
            if (session != null) {
                java.security.cert.Certificate[] certs = session.getPeerCertificates();
                if (certs.length > 0 && certs[0] instanceof X509Certificate x509) {
                    return new RuntimeScalar(x509.getSubjectX500Principal().getName()).getList();
                }
            }
        } catch (Exception e) {
            // ignore
        }
        return new RuntimeScalar("").getList();
    }

    /**
     * _peer_certificate_issuer($glob)
     * Returns the peer certificate issuer name.
     */
    public static RuntimeList _peer_certificate_issuer(RuntimeArray args, int ctx) {
        try {
            SocketIO socketIO = getSocketIO(args.get(0));
            SSLSession session = socketIO == null ? null : socketIO.tlsSession();
            if (session != null) {
                java.security.cert.Certificate[] certs = session.getPeerCertificates();
                if (certs.length > 0 && certs[0] instanceof X509Certificate x509) {
                    return new RuntimeScalar(x509.getIssuerX500Principal().getName()).getList();
                }
            }
        } catch (Exception e) {
            // ignore
        }
        return new RuntimeScalar("").getList();
    }

    /**
     * _peer_certificate($glob, $field)
     * Returns peer certificate info. If $field is provided, returns that field.
     * Without a field, returns 1 if a peer certificate exists, 0 otherwise.
     */
    public static RuntimeList _peer_certificate(RuntimeArray args, int ctx) {
        try {
            SocketIO socketIO = getSocketIO(args.get(0));
            String field = args.size() > 1 ? args.get(1).toString() : "";
            SSLSession session = socketIO == null ? null : socketIO.tlsSession();
            if (session != null) {
                java.security.cert.Certificate[] certs = session.getPeerCertificates();
                if (certs.length > 0 && certs[0] instanceof X509Certificate x509) {
                    if (field.isEmpty()) {
                        return new RuntimeScalar(1).getList();
                    }
                    switch (field) {
                        case "subject_name":
                        case "commonName":
                            return new RuntimeScalar(x509.getSubjectX500Principal().getName()).getList();
                        case "issuer_name":
                            return new RuntimeScalar(x509.getIssuerX500Principal().getName()).getList();
                        case "not_before":
                            return new RuntimeScalar(x509.getNotBefore().getTime() / 1000).getList();
                        case "not_after":
                            return new RuntimeScalar(x509.getNotAfter().getTime() / 1000).getList();
                        default:
                            return new RuntimeScalar("").getList();
                    }
                }
            }
        } catch (Exception e) {
            // ignore
        }
        return new RuntimeScalar(0).getList();
    }

    /**
     * _stop_ssl($glob)
     * Not fully implementable with SSLSocket wrapping approach,
     * but we can close the SSL session.
     */
    public static RuntimeList _stop_ssl(RuntimeArray args, int ctx) {
        // SSLSocket doesn't support downgrading back to plain socket
        // Just return success — the socket will be closed normally
        return new RuntimeScalar(1).getList();
    }

    /**
     * _is_ssl($glob)
     * Returns 1 if the socket is currently SSL-wrapped.
     */
    public static RuntimeList _is_ssl(RuntimeArray args, int ctx) {
        try {
            SocketIO socketIO = getSocketIO(args.get(0));
            if (socketIO != null && socketIO.isTls()) {
                return new RuntimeScalar(1).getList();
            }
        } catch (Exception e) {
            // ignore
        }
        return new RuntimeScalar(0).getList();
    }

    /**
     * Return bytes already decrypted and buffered by the Java TLS layer.
     * This mirrors IO::Socket::SSL::pending, which Net::HTTP checks before
     * using select() on the underlying socket.
     */
    public static RuntimeList _pending(RuntimeArray args, int ctx) {
        try {
            SocketIO socketIO = getSocketIO(args.get(0));
            if (socketIO != null && socketIO.isTls()) {
                return new RuntimeScalar(socketIO.available()).getList();
            }
        } catch (Exception e) {
            // ignore
        }
        return new RuntimeScalar(0).getList();
    }

    // Capability queries — Java supports most of these natively
    public static RuntimeList can_client_sni(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();
    }

    public static RuntimeList can_server_sni(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();
    }

    public static RuntimeList get_servername(RuntimeArray args, int ctx) {
        SocketIO socket = getSocketIO(args.get(0));
        if (socket != null && socket.tlsSession() instanceof ExtendedSSLSession session) {
            for (SNIServerName name : session.getRequestedServerNames()) {
                if (name instanceof SNIHostName hostname) {
                    return new RuntimeScalar(hostname.getAsciiName()).getList();
                }
            }
        }
        return new RuntimeScalar().getList();
    }

    public static RuntimeList alpn_selected(RuntimeArray args, int ctx) {
        SocketIO socket = getSocketIO(args.get(0));
        String protocol = socket == null ? null : socket.tlsApplicationProtocol();
        if (protocol == null || protocol.isEmpty()) {
            return new RuntimeScalar().getList();
        }
        return new RuntimeScalar(protocol.getBytes(StandardCharsets.ISO_8859_1)).getList();
    }

    public static RuntimeList can_alpn(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();
    }

    public static RuntimeList can_npn(RuntimeArray args, int ctx) {
        return new RuntimeScalar(0).getList(); // NPN deprecated, Java doesn't support it
    }

    public static RuntimeList can_ecdh(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();
    }

    public static RuntimeList can_ipv6(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList(); // Java supports IPv6
    }

    public static RuntimeList can_ocsp(RuntimeArray args, int ctx) {
        return new RuntimeScalar(0).getList(); // OCSP not implemented
    }

    public static RuntimeList can_ticket_keycb(RuntimeArray args, int ctx) {
        return new RuntimeScalar(0).getList();
    }

    public static RuntimeList can_multi_cert(RuntimeArray args, int ctx) {
        return new RuntimeScalar(0).getList();
    }

    // ---- Helper methods ----

    /**
     * Extract SocketIO from a Perl glob/filehandle scalar.
     * Uses RuntimeIO.getRuntimeIO() which handles all glob/reference variants.
     */
    private static SocketIO getSocketIO(RuntimeScalar scalar) {
        try {
            RuntimeIO runtimeIO = RuntimeIO.getRuntimeIO(scalar);
            if (runtimeIO != null) {
                return runtimeIO.getSocketHandle();
            }
        } catch (Exception e) {
            // ignore
        }
        return null;
    }

    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        public void checkClientTrusted(X509Certificate[] certs, String authType) {
        }

        public void checkServerTrusted(X509Certificate[] certs, String authType) {
        }
    };

    /**
     * Builds an SSLContext that skips certificate verification for callers that
     * explicitly request {@code SSL_VERIFY_NONE}.
     */
    private static SSLContext createInsecureSSLContext() throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{TRUST_ALL}, null); // lgtm[java/insecure-trustmanager]
        return context;
    }

    private static SSLContext createCustomSSLContext(String caFile, String caPath, boolean requireCa) throws Exception {
        TrustManagerFactory trust = customTrust(caFile, caPath, requireCa);
        if (trust == null) {
            return SSLContext.getDefault();
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        return context;
    }

    /** Load explicit CA certificates for either JSSE transport. */
    private static TrustManagerFactory customTrust(String caFile, String caPath, boolean requireCa) throws Exception {
        if (caFile == null && caPath == null) {
            return null;
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null); // Initialize empty

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        int certCount = 0;

        // Load certificates from CA file
        if (caFile != null && !caFile.isEmpty()) {
            try (InputStream is = new FileInputStream(caFile)) {
                for (java.security.cert.Certificate cert : cf.generateCertificates(is)) {
                    trustStore.setCertificateEntry("ca-" + certCount++, cert);
                }
            }
        }

        // Load certificates from CA directory (*.pem, *.crt files)
        if (caPath != null && !caPath.isEmpty()) {
            Path dir = Path.of(caPath);
            if (Files.isDirectory(dir)) {
                try (var stream = Files.newDirectoryStream(dir, "*.{pem,crt,cer}")) {
                    for (Path file : stream) {
                        try (InputStream is = new FileInputStream(file.toFile())) {
                            for (java.security.cert.Certificate cert : cf.generateCertificates(is)) {
                                trustStore.setCertificateEntry("ca-" + certCount++, cert);
                            }
                        } catch (Exception e) {
                            // Skip invalid cert files
                        }
                    }
                }
            }
        }

        if (certCount == 0) {
            if (requireCa) {
                throw new SSLException("No certificates loaded from the configured CA file or path");
            }
            return null;
        }

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);

        return tmf;
    }

    static SSLContext createDefaultVerifiedSSLContext() throws Exception {
        SSLContext systemCaContext = HttpTiny.createSystemCaSSLContext();
        return systemCaContext != null ? systemCaContext : SSLContext.getDefault();
    }
}
