package org.perlonjava.runtime.perlmodule;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class IOSocketSSLSystemCaTest {
    private static final String UNTRUSTED_CERTIFICATE = """
            -----BEGIN CERTIFICATE-----
            MIICyjCCAbICCQDs6RIM8k4gyDANBgkqhkiG9w0BAQsFADAnMSUwIwYDVQQDDBxQ
            ZXJsT25KYXZhIHVudHJ1c3RlZCB0ZXN0IENBMB4XDTI2MTIyNjIwMjMzMFoXDTM2
            MTIyMzIwMjMzMFowJzElMCMGA1UEAwwcUGVybE9uSmF2YSB1bnRydXN0ZWQgdGVz
            dCBDQTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAMsqeR2KpGyf9xXQ
            cx5FIgX2TTzJhKbpY5ZTzBcnJ58WrKbH8XO+AVbBVRBx2eS4tWyLBt3ocVMW339Q
            Z/bLh6w50r/DksqbXRBzz6qiJB9hR7Ms1smOSU17fw6wnw2Y/Syg86Ri8Q4t8V3k
            XYJnKWpDxQHshudbnfGpHVt6GQXM1UQgXYDy6xQH62gLs1l6WwwA9XrqPv1w3xNw
            +6BhI2aUKbbidC/ABT9gAebv6Yj7dy5fQ9lwptTe1uo5nYfon7IORnCnKud1icR/
            R0Mg5QhF6FzmD/4OMhXSP7s0rHJyEIO9mZfojAcywkODJvY4TqHHQ3Ah5/rI1SqQ
            OzA5yysCAwEAATANBgkqhkiG9w0BAQsFAAOCAQEAFXmgmxYPKCtUWKKLTGU54lZN
            IdqFkJLmAO6eZejPKIH6DP3EZxFboKEGBxsy4nlQ9ilu6m4d3sMJTlgSI91ZQqnE
            IGa3NTnAskOyAUx02h1IZFEPhEFzrVPsyZJU91cGbohOZwhr2twORVLUDDaocXpp
            Iso9K9bA9PO0LMjl7yrS81olGOATgAcfHq4yS5DNoy90puAABydLz84no6ovuIn4
            IRtFAGYPNP8Vm4GcySsy5XBD7qQs/DVyEWTqaNfathD/DIXLzTBz0oIBTVQgyIhG
            N9Ka5YfPjj/sI18C4omf3NDOtPB8Unl+lFLPO773D058H7QB02sLQ9Ksdc57Uw==
            -----END CERTIFICATE-----
            """;

    @Test
    void defaultVerifiedContextCombinesSystemAndJvmRoots() throws Exception {
        Path systemCaBundle = Files.createTempFile("perlonjava-system-ca", ".pem");
        try {
            copyResource("/module/Net-SSLeay/t/data/root-ca.cert.pem", systemCaBundle);
            TrustManager[] managers = HttpTiny.createSystemCaTrustManagers(List.of(systemCaBundle));
            assertNotNull(managers);
            X509TrustManager combined = findX509TrustManager(managers);

            X509Certificate[] serverChain = readCertificatesFromResource(
                    "/module/Net-SSLeay/t/data/simple-cert.certchain.pem");
            assertDoesNotThrow(() -> combined.checkServerTrusted(
                    serverChain, serverChain[0].getPublicKey().getAlgorithm()),
                    "a server chain issued by the configured system CA is trusted");

            X509Certificate untrusted = readCertificatesFromPem(UNTRUSTED_CERTIFICATE)[0];
            assertThrows(CertificateException.class, () -> combined.checkServerTrusted(
                    new X509Certificate[] { untrusted }, untrusted.getPublicKey().getAlgorithm()),
                    "an unrelated self-signed certificate remains untrusted");

            X509TrustManager jvmDefaults = defaultJvmTrustManager();
            List<String> combinedIssuers = Arrays.stream(combined.getAcceptedIssuers())
                    .map(IOSocketSSLSystemCaTest::encodedCertificate)
                    .collect(Collectors.toList());
            assertTrue(Arrays.stream(jvmDefaults.getAcceptedIssuers())
                    .map(IOSocketSSLSystemCaTest::encodedCertificate)
                    .anyMatch(combinedIssuers::contains),
                    "the combined context retains JVM trust roots");
        } finally {
            Files.deleteIfExists(systemCaBundle);
        }
    }

    private void copyResource(String resource, Path target) throws Exception {
        try (InputStream input = getClass().getResourceAsStream(resource)) {
            assertNotNull(input);
            Files.copy(input, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private X509Certificate[] readCertificatesFromResource(String resource) throws Exception {
        try (InputStream input = getClass().getResourceAsStream(resource)) {
            assertNotNull(input);
            return CertificateFactory.getInstance("X.509").generateCertificates(input).stream()
                    .map(X509Certificate.class::cast)
                    .toArray(X509Certificate[]::new);
        }
    }

    private X509Certificate[] readCertificatesFromPem(String pem) throws Exception {
        return CertificateFactory.getInstance("X.509").generateCertificates(
                        new java.io.ByteArrayInputStream(pem.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
                .stream()
                .map(X509Certificate.class::cast)
                .toArray(X509Certificate[]::new);
    }

    private static X509TrustManager findX509TrustManager(TrustManager[] managers) {
        return Arrays.stream(managers)
                .filter(X509TrustManager.class::isInstance)
                .map(X509TrustManager.class::cast)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No X.509 trust manager"));
    }

    private static X509TrustManager defaultJvmTrustManager() throws Exception {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        factory.init((java.security.KeyStore) null);
        return findX509TrustManager(factory.getTrustManagers());
    }

    private static String encodedCertificate(X509Certificate certificate) {
        try {
            return java.util.Base64.getEncoder().encodeToString(certificate.getEncoded());
        } catch (CertificateException e) {
            throw new IllegalStateException(e);
        }
    }
}
