package org.perlonjava.runtime.io;

import org.bouncycastle.est.jcajce.JsseDefaultHostnameAuthorizer;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Set;

/** Drives JSSE over the socket's existing selectable TCP channel. */
final class TlsSocketTransport {
    static final int COMPLETE = 1;
    static final int WANT_READ = 2;
    static final int WANT_WRITE = 3;

    private final SocketChannel channel;
    private final SSLEngine engine;
    private final String peerIdentity;
    private final ByteBuffer empty = ByteBuffer.allocate(0);
    // Ciphertext input and plaintext output are in write mode between calls.
    private ByteBuffer encryptedIn;
    private ByteBuffer plaintext;
    // Ciphertext output is in read mode between calls.
    private ByteBuffer encryptedOut;
    private boolean started;
    private boolean established;
    private boolean inputClosed;
    private boolean needsNetworkBytes;
    private int want;
    private byte[] unacknowledgedWrite;
    private IOException failure;

    TlsSocketTransport(SocketChannel channel, SSLEngine engine, String peerIdentity) {
        this.channel = channel;
        this.engine = engine;
        this.peerIdentity = peerIdentity;
        SSLSession session = engine.getSession();
        encryptedIn = ByteBuffer.allocate(session.getPacketBufferSize());
        encryptedOut = ByteBuffer.allocate(session.getPacketBufferSize());
        encryptedOut.flip();
        plaintext = ByteBuffer.allocate(session.getApplicationBufferSize());
    }

    synchronized SSLSession session() {
        return established ? engine.getSession() : null;
    }

    synchronized int pending() {
        return plaintext.position();
    }

    synchronized boolean hasBufferedRead() {
        return pending() > 0 || (established && (failure != null || inputClosed || engine.isInboundDone()
                || (!needsNetworkBytes && encryptedIn.position() > 0)));
    }

    synchronized int want() {
        return want;
    }

    synchronized int handshake() throws IOException {
        if (failure != null) {
            throw failure;
        }
        try {
            if (!started) {
                engine.beginHandshake();
                started = true;
            }
            if (!established) {
                want = driveHandshake();
                if (want == COMPLETE) {
                    if (engine.isInboundDone() || engine.isOutboundDone()) {
                        throw new SSLException("TLS connection closed during handshake");
                    }
                    // JSSE can validate the SNI name before the configured
                    // peer host. Check the reference identity independently
                    // when the application supplied a different SNI name.
                    if (peerIdentity != null && !new JsseDefaultHostnameAuthorizer(Set.of())
                            .verified(peerIdentity, engine.getSession())) {
                        throw new SSLException("Certificate hostname does not match " + peerIdentity);
                    }
                    established = true;
                }
            }
            return established ? COMPLETE : want;
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    synchronized int read(ByteBuffer target) throws IOException {
        if (!target.hasRemaining()) {
            return 0;
        }
        if (inputClosed) {
            return -1;
        }
        if (failure != null) {
            throw failure;
        }
        try {
            if (handshake() != COMPLETE) {
                return 0;
            }
            while (pending() == 0 && !engine.isInboundDone()) {
                want = driveHandshake();
                if (want != COMPLETE) {
                    return 0;
                }
                if (!engine.isInboundDone() && !unwrap(false)) {
                    want = WANT_READ;
                    return 0;
                }
            }
            if (pending() == 0) {
                return -1;
            }
            plaintext.flip();
            int count = Math.min(target.remaining(), plaintext.remaining());
            target.put(plaintext.slice(plaintext.position(), count));
            plaintext.position(plaintext.position() + count);
            plaintext.compact();
            return count;
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    synchronized int write(ByteBuffer source) throws IOException {
        if (!source.hasRemaining()) {
            return 0;
        }
        if (failure != null) {
            throw failure;
        }
        try {
            if (handshake() != COMPLETE) {
                return 0;
            }
            if (unacknowledgedWrite != null) {
                // Perl retries the same plaintext after EAGAIN. Acknowledge it
                // only once the previously produced ciphertext has been sent.
                int consumed = unacknowledgedWrite.length;
                if (source.remaining() < consumed || !ByteBuffer.wrap(unacknowledgedWrite)
                        .equals(source.slice(source.position(), consumed))) {
                    throw new SSLException("TLS write retry changed the pending bytes");
                }
                if (!flushOutput()) {
                    want = WANT_WRITE;
                    return 0;
                }
                source.position(source.position() + consumed);
                unacknowledgedWrite = null;
                return consumed;
            }
            while (true) {
                want = driveHandshake();
                if (want != COMPLETE) {
                    return 0;
                }
                SSLEngineResult result = wrap(source);
                if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
                    throw new SSLException("TLS output is closed");
                }
                if (!flushOutput()) {
                    int consumed = result.bytesConsumed();
                    if (consumed > 0) {
                        source.position(source.position() - consumed);
                        unacknowledgedWrite = new byte[consumed];
                        source.duplicate().get(unacknowledgedWrite);
                    }
                    want = WANT_WRITE;
                    return 0;
                }
                if (result.bytesConsumed() > 0) {
                    return result.bytesConsumed();
                }
            }
        } catch (IOException e) {
            failure = e;
            throw e;
        }
    }

    synchronized void closeInput() throws IOException {
        channel.shutdownInput();
        plaintext.clear();
        inputClosed = true;
    }

    synchronized boolean closeOutbound() throws IOException {
        // A deferred but untouched connection has no TLS session to close.
        if (!started || failure != null) {
            return true;
        }
        if (!flushOutput()) {
            want = WANT_WRITE;
            return false;
        }
        engine.closeOutbound();
        while (!engine.isOutboundDone()) {
            wrap(empty);
            if (!flushOutput()) {
                want = WANT_WRITE;
                return false;
            }
        }
        return true;
    }

    private int driveHandshake() throws IOException {
        while (true) {
            if (!flushOutput()) {
                return WANT_WRITE;
            }
            switch (engine.getHandshakeStatus()) {
                case NOT_HANDSHAKING, FINISHED -> {
                    return COMPLETE;
                }
                case NEED_TASK -> {
                    Runnable task;
                    while ((task = engine.getDelegatedTask()) != null) {
                        task.run();
                    }
                }
                case NEED_WRAP -> wrap(empty);
                case NEED_UNWRAP, NEED_UNWRAP_AGAIN -> {
                    boolean again = engine.getHandshakeStatus()
                            == SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN;
                    if (!unwrap(again)) {
                        return WANT_READ;
                    }
                }
            }
        }
    }

    private SSLEngineResult wrap(ByteBuffer source) throws IOException {
        while (true) {
            encryptedOut.clear();
            SSLEngineResult result = engine.wrap(source, encryptedOut);
            encryptedOut.flip();
            if (result.getStatus() != SSLEngineResult.Status.BUFFER_OVERFLOW) {
                return result;
            }
            int packetSize = engine.getSession().getPacketBufferSize();
            if (packetSize <= encryptedOut.capacity()) {
                throw new SSLException("TLS packet exceeds the session buffer");
            }
            encryptedOut = ByteBuffer.allocate(packetSize);
        }
    }

    private boolean unwrap(boolean again) throws IOException {
        while (true) {
            if (!again && (needsNetworkBytes || encryptedIn.position() == 0)) {
                int count = channel.read(encryptedIn);
                if (count == 0) {
                    return false;
                }
                if (count < 0) {
                    engine.closeInbound();
                    return true;
                }
                needsNetworkBytes = false;
            }
            encryptedIn.flip();
            SSLEngineResult result = engine.unwrap(encryptedIn, plaintext);
            encryptedIn.compact();
            switch (result.getStatus()) {
                case OK, CLOSED -> {
                    return true;
                }
                case BUFFER_OVERFLOW -> plaintext = resize(plaintext,
                        plaintext.position() + engine.getSession().getApplicationBufferSize());
                case BUFFER_UNDERFLOW -> {
                    if (!encryptedIn.hasRemaining()) {
                        encryptedIn = resize(encryptedIn, engine.getSession().getPacketBufferSize());
                    }
                    needsNetworkBytes = true;
                    again = false;
                    if (result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK
                            || result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                        return true;
                    }
                }
            }
        }
    }

    private boolean flushOutput() throws IOException {
        while (encryptedOut.hasRemaining()) {
            if (channel.write(encryptedOut) == 0) {
                return false;
            }
        }
        return true;
    }

    private static ByteBuffer resize(ByteBuffer buffer, int capacity) throws SSLException {
        if (capacity <= buffer.capacity()) {
            throw new SSLException("TLS record exceeds the session buffer");
        }
        ByteBuffer larger = ByteBuffer.allocate(capacity);
        buffer.flip();
        return larger.put(buffer);
    }
}
