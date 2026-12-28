package org.perlonjava.runtime.io;

import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.PerlRuntimeTestBase;
import org.perlonjava.runtime.operators.IOOperator;
import org.perlonjava.runtime.perlmodule.IOPoll;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeContextType.SCALAR;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

@Tag("unit")
class TlsSocketReadinessTest extends PerlRuntimeTestBase {
    private static final String CERT_DIR = "src/test/resources/module/Net-SSLeay/t/data/";
    private static final int POLLIN = 0x0001;

    @Test
    void selectAndPollSeePlaintextAfterTheNetworkRecordHasBeenRead() throws Exception {
        var serverContext = SslContextBuilder.forServer(
                new File(CERT_DIR + "simple-cert.certchain.pem"),
                new File(CERT_DIR + "simple-cert.key.pem"))
                .sslProvider(SslProvider.JDK).protocols("TLSv1.2").build();
        var clientContext = SslContextBuilder.forClient()
                .trustManager(new File(CERT_DIR + "root-ca.cert.pem"))
                .sslProvider(SslProvider.JDK).protocols("TLSv1.2").build();

        try (ServerSocketChannel listener = ServerSocketChannel.open(StandardProtocolFamily.INET)) {
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            try (SocketChannel clientChannel = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel serverChannel = listener.accept();
                 Selector selector = Selector.open()) {
                SocketIO client = new SocketIO(clientChannel, StandardProtocolFamily.INET);
                SocketIO server = new SocketIO(serverChannel, StandardProtocolFamily.INET);
                clientChannel.setOption(StandardSocketOptions.SO_SNDBUF, 4096);
                client.setBlocking(false);
                server.setBlocking(false);
                client.installTls(clientContext.newEngine(UnpooledByteBufAllocator.DEFAULT,
                        "simple-cert.net-ssleay.example", listener.socket().getLocalPort()), null);
                server.installTls(serverContext.newEngine(UnpooledByteBufAllocator.DEFAULT), null);
                handshake(client, server);

                RuntimeIO serverIO = new RuntimeIO(server);
                RuntimeScalar fd = serverIO.fileno();
                try {
                    byte[] bits = new byte[fd.getInt() / 8 + 1];
                    bits[fd.getInt() / 8] = (byte) (1 << (fd.getInt() % 8));
                    assertEquals(0, select(bits), "idle TLS socket is not selectable for reading");
                    assertEquals(0, poll(fd), "idle TLS socket is not readable in poll");

                    assertEquals(4, client.syswrite("data").getInt());
                    serverChannel.register(selector, SelectionKey.OP_READ);
                    assertEquals(1, selector.select(3_000), "TLS record reaches the socket");
                    selector.selectedKeys().clear();
                    assertEquals("d", server.sysread(1).toString());
                    assertEquals(3, server.available());
                    assertEquals(0, selector.selectNow(), "the network record has been consumed");
                    assertEquals(1, select(bits), "select sees buffered plaintext");
                    assertEquals(1, poll(fd), "poll sees buffered plaintext");
                    assertEquals("ata", server.sysread(3).toString());
                    assertEquals(0, select(bits), "select stops reporting the drained buffer");
                    assertEquals(0, poll(fd), "poll stops reporting the drained buffer");

                    verifyWriteRetry(client, server);
                } finally {
                    serverIO.close();
                }
            }
        }
    }

    private static void verifyWriteRetry(SocketIO client, SocketIO server) throws Exception {
        StringBuilder payload = new StringBuilder();
        for (int i = 0; i < 96; i++) {
            payload.append(String.format("%04d", i)).append("x".repeat(8192));
        }
        int sent = 0;
        while (sent < payload.length()) {
            RuntimeScalar write = client.syswrite(payload.substring(sent));
            if (!write.getDefinedBoolean()) {
                break;
            }
            sent += write.getInt();
        }
        assertTrue(sent < payload.length(), "limited send buffer causes a nonblocking retry");

        StringBuilder received = new StringBuilder();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (received.length() < payload.length() && System.nanoTime() < deadline) {
            RuntimeScalar read = server.sysread(8192);
            if (read.getDefinedBoolean()) {
                received.append(read.toString());
            }
            if (sent < payload.length()) {
                RuntimeScalar write = client.syswrite(payload.substring(sent));
                if (write.getDefinedBoolean()) {
                    sent += write.getInt();
                }
            }
            if (!read.getDefinedBoolean()) {
                Thread.sleep(1);
            }
        }
        assertEquals(payload.length(), sent, "every plaintext byte is acknowledged");
        assertTrue(payload.toString().contentEquals(received), "retry preserves the complete payload");
    }

    private static void handshake(SocketIO client, SocketIO server) throws Exception {
        boolean clientDone = false;
        boolean serverDone = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while ((!clientDone || !serverDone) && System.nanoTime() < deadline) {
            clientDone = clientDone || client.continueTls() == TlsSocketTransport.COMPLETE;
            serverDone = serverDone || server.continueTls() == TlsSocketTransport.COMPLETE;
            Thread.sleep(1);
        }
        assertTrue(clientDone && serverDone, "complete the TLS handshake");
    }

    private static int select(byte[] bits) {
        RuntimeScalar readBits = new RuntimeScalar(bits.clone());
        return IOOperator.select(new RuntimeList(
                readBits, scalarUndef, scalarUndef, new RuntimeScalar(0)), SCALAR).getInt();
    }

    private static int poll(RuntimeScalar fd) {
        var args = new RuntimeArray(new RuntimeScalar(0), fd, new RuntimeScalar(POLLIN));
        return IOPoll.poll(args, SCALAR).scalar().getInt();
    }
}
