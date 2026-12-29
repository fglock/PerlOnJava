package org.perlonjava.runtime.io;

import org.perlonjava.runtime.runtimetypes.DualVar;
import org.perlonjava.runtime.runtimetypes.ErrnoVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectableChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.perlonjava.runtime.runtimetypes.RuntimeIO.handleIOException;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;

/**
 * The SocketIO class provides a simplified interface for socket operations,
 * supporting both client and server socket functionalities. It allows for
 * binding, connecting, listening, accepting connections, and reading/writing
 * data over sockets.
 */
public class SocketIO implements IOHandle {
    @Override
    public ThreadInheritancePolicy threadInheritancePolicy() {
        return ThreadInheritancePolicy.SHARED_TRANSPORT;
    }
    // Socket options storage: key is "level:optname", value is the option value
    private final Map<String, Integer> socketOptions;
    private Socket socket;
    private ServerSocket serverSocket;
    private SocketChannel socketChannel;
    private SelectableChannel sslSelectChannel;
    private TlsSocketTransport tlsTransport;
    private ServerSocketChannel serverSocketChannel;
    private InputStream inputStream;
    private OutputStream outputStream;
    private boolean isEOF;
    private boolean blocking = true;
    private int socketType = org.perlonjava.runtime.perlmodule.Socket.SOCK_STREAM;
    private CharsetDecoderHelper decoderHelper;
    // Track the protocol family for server socket conversion in listen()
    private ProtocolFamily protocolFamily;
    // Track bound address for lazy server socket creation in listen()
    private SocketAddress boundAddress;
    // DatagramChannel for UDP sockets
    private DatagramChannel datagramChannel;
    // Last received sender address for recv() return value
    private SocketAddress lastReceivedFrom;
    private byte[] peekedDatagram;
    private SocketAddress peekedDatagramFrom;
    // Datagram socketpair peer tracking. Java UDP channels do not report the
    // local peer-closed error that Perl's poll/select tests rely on.
    private SocketIO datagramPeer;
    private SocketIO streamPeer;
    private boolean closed;
    private boolean datagramErrorPending;

    /**
     * Constructs a SocketIO instance for a client socket.
     *
     * @param socket the client socket to be used for communication
     */
    public SocketIO(Socket socket) {
        this.socket = socket;
        this.socketOptions = new HashMap<>();
        this.socketType = org.perlonjava.runtime.perlmodule.Socket.SOCK_STREAM;
        try {
            if (this.socket != null) {
                this.inputStream = this.socket.getInputStream();
                this.outputStream = this.socket.getOutputStream();
                // Get the socket channel for native socket option support
                this.socketChannel = this.socket.getChannel();
            }
        } catch (IOException e) {
            handleIOException(e, "Failed to initialize socket streams");
        }
    }

    /**
     * Constructs a SocketIO instance for a server socket.
     *
     * @param serverSocket the server socket to be used for accepting connections
     */
    public SocketIO(ServerSocket serverSocket) {
        this.serverSocket = serverSocket;
        this.socketOptions = new HashMap<>();
        this.socketType = org.perlonjava.runtime.perlmodule.Socket.SOCK_STREAM;
        // Get the server socket channel for native socket option support
        this.serverSocketChannel = this.serverSocket.getChannel();
    }

    /**
     * Constructs a SocketIO instance for a server socket with explicit channel.
     *
     * @param serverSocket        the server socket to be used for accepting connections
     * @param serverSocketChannel the server socket channel for native socket option support
     */
    public SocketIO(ServerSocket serverSocket, ServerSocketChannel serverSocketChannel) {
        this.serverSocket = serverSocket;
        this.serverSocketChannel = serverSocketChannel;
        this.socketOptions = new HashMap<>();
        this.socketType = org.perlonjava.runtime.perlmodule.Socket.SOCK_STREAM;
    }

    /**
     * Constructs a SocketIO instance from a SocketChannel (unconnected).
     * Created by Perl's socket() builtin for SOCK_STREAM. The socket can
     * later be used with connect() (client) or bind()+listen() (server).
     *
     * @param channel the unconnected socket channel
     * @param family  the protocol family (INET, INET6, etc.)
     */
    public SocketIO(SocketChannel channel, ProtocolFamily family) {
        this(channel, family, org.perlonjava.runtime.perlmodule.Socket.SOCK_STREAM);
    }

    public SocketIO(SocketChannel channel, ProtocolFamily family, int socketType) {
        this.socketChannel = channel;
        this.protocolFamily = family;
        this.socketOptions = new HashMap<>();
        this.socketType = socketType;
        initializeInternetSocketStreams();
    }

    private void initializeInternetSocketStreams() {
        if (socketChannel == null || protocolFamily == StandardProtocolFamily.UNIX) {
            return;
        }
        try {
            this.socket = socketChannel.socket();
            // java.net.Socket streams cannot be obtained while their channel is
            // non-blocking (IllegalBlockingModeException). Non-blocking sockets
            // use SocketChannel reads/writes below and initialize streams only
            // if they later transition back to blocking mode.
            if (socketChannel.isConnected() && socketChannel.isBlocking()) {
                this.inputStream = socket.getInputStream();
                this.outputStream = socket.getOutputStream();
            }
        } catch (IOException e) {
            handleIOException(e, "Failed to initialize socket streams");
        }
    }

    /**
     * Constructs a SocketIO instance from a DatagramChannel for UDP sockets.
     *
     * @param channel the datagram channel
     * @param family  the protocol family (INET, INET6, etc.)
     */
    public SocketIO(DatagramChannel channel, ProtocolFamily family) {
        this.datagramChannel = channel;
        this.protocolFamily = family;
        this.socketOptions = new HashMap<>();
        this.socketType = org.perlonjava.runtime.perlmodule.Socket.SOCK_DGRAM;
    }

    public void setDatagramPeer(SocketIO peer) {
        this.datagramPeer = peer;
    }

    public void setStreamPeer(SocketIO peer) {
        this.streamPeer = peer;
    }

    public boolean hasPendingDatagramError() {
        return datagramErrorPending;
    }

    private boolean hasClosedDatagramPeer() {
        return datagramPeer != null && datagramPeer.closed;
    }

    private boolean hasClosedStreamPeer() {
        return streamPeer != null && streamPeer.closed;
    }

    /** Return the connected channel used by zero-copy file transfers. */
    public SocketChannel channelForTransfer() throws IOException {
        if (isTls()) {
            throw new IOException("TLS requires buffered file transfers");
        }
        if (!ensureConnected() || hasClosedStreamPeer()) {
            getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
            return null;
        }
        return socketChannel;
    }

    private RuntimeScalar consumeDatagramConnectionRefused() {
        datagramErrorPending = false;
        getGlobalVariable("main::!").set(ErrnoVariable.ECONNREFUSED());
        return scalarUndef;
    }

    /**
     * Binds the socket to a specific address and port.
     *
     * @param address the IP address to bind to
     * @param port    the port number to bind to
     * @return a RuntimeScalar indicating success (true) or failure (false)
     */
    public RuntimeScalar bind(String address, int port) {
        try {
            InetSocketAddress bindAddr = new InetSocketAddress(address, port);
            if (datagramChannel != null) {
                datagramChannel.bind(bindAddr);
                this.boundAddress = bindAddr;
            } else if (socketChannel != null) {
                socketChannel.bind(bindAddr);
                this.boundAddress = bindAddr;
            } else if (socket != null) {
                socket.bind(bindAddr);
                this.boundAddress = bindAddr;
            } else if (serverSocket != null) {
                serverSocket.bind(bindAddr);
                this.boundAddress = bindAddr;
            } else {
                throw new IllegalStateException("No socket available to bind");
            }
            return scalarTrue;
        } catch (IOException e) {
            return handleIOException(e, "bind operation failed");
        }
    }

    public RuntimeScalar bindUnix(String path) {
        try {
            UnixDomainSocketAddress bindAddr = UnixDomainSocketAddress.of(path);
            if (socketChannel == null || protocolFamily != StandardProtocolFamily.UNIX) {
                throw new IllegalStateException("No Unix socket available to bind");
            }

            socketChannel.close();
            socketChannel = null;
            serverSocketChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            serverSocketChannel.configureBlocking(blocking);
            serverSocketChannel.bind(bindAddr);
            boundAddress = bindAddr;
            return scalarTrue;
        } catch (IOException e) {
            return handleIOException(e, "Unix bind operation failed");
        }
    }

    /**
     * Connects the client socket to a remote address and port.
     * Initializes input/output streams after successful connection.
     *
     * @param address the remote IP address to connect to
     * @param port    the remote port number to connect to
     * @return a RuntimeScalar indicating success (true) or failure (false)
     */
    public RuntimeScalar connect(String address, int port) {
        if (socket == null && socketChannel == null && datagramChannel == null) {
            throw new IllegalStateException("No socket available to connect");
        }
        try {
            InetSocketAddress target = new InetSocketAddress(address, port);

            if (datagramChannel != null) {
                datagramChannel.connect(target);
                return scalarTrue;
            }

            // Use SocketChannel for non-blocking connect support
            if (socketChannel != null && !blocking) {
                // If there's already a pending connection (second connect() call from
                // IO::Socket->connect to check if the non-blocking connect succeeded),
                // use finishConnect() instead of connect().
                // On POSIX, the second connect() returns EISCONN if connected, or the
                // actual error (ECONNREFUSED, etc.) if the connection failed.
                if (socketChannel.isConnectionPending()) {
                    try {
                        boolean finished = socketChannel.finishConnect();
                        if (finished) {
                            // Connection completed — return EISCONN to match POSIX behavior
                            initializeInternetSocketStreams();
                            getGlobalVariable("main::!").set(ErrnoVariable.EISCONN());
                            return scalarUndef;
                        }
                        // Still pending
                        getGlobalVariable("main::!").set(ErrnoVariable.EINPROGRESS());
                        return scalarUndef;
                    } catch (java.net.ConnectException e) {
                        getGlobalVariable("main::!").set(ErrnoVariable.ECONNREFUSED());
                        return scalarUndef;
                    } catch (IOException e) {
                        handleIOException(e, "connect operation failed");
                        return scalarUndef;
                    }
                }

                // If already connected, return EISCONN
                if (socketChannel.isConnected()) {
                    getGlobalVariable("main::!").set(ErrnoVariable.EISCONN());
                    return scalarUndef;
                }

                // Auto-bind to the wildcard address if not already bound so
                // getsockname() returns *some* local address even before the
                // connection completes (Java NIO doesn't expose the local
                // address until finishConnect() otherwise).
                // We bind to the wildcard (0.0.0.0:0) instead of the target's
                // IP because we cannot bind to an address we don't own — doing
                // so fails with "Can't assign requested address" for any
                // remote target. The kernel will pick the proper source
                // address based on routing once the connect proceeds.
                if (socketChannel.getLocalAddress() == null) {
                    try {
                        socketChannel.bind(new InetSocketAddress(0));
                    } catch (IOException ignore) {
                        // If even wildcard bind fails, fall through to connect
                        // and let it surface the real error.
                    }
                }
                boolean connected = socketChannel.connect(target);
                if (!connected) {
                    // Connection in progress — set EINPROGRESS
                    // Return undef (not false) to match Perl 5's connect() behavior.
                    // IO::Socket::IP relies on `defined connect(...)` to detect failure.
                    getGlobalVariable("main::!").set(ErrnoVariable.EINPROGRESS());
                    return scalarUndef;
                }
                // Connected immediately
                initializeInternetSocketStreams();
                return scalarTrue;
            }

            // Blocking connect via Socket API
            if (socket != null) {
                socket.connect(target);
            } else {
                socketChannel.connect(target);
                this.socket = socketChannel.socket();
            }
            // Initialize streams after successful connection
            this.inputStream = socket.getInputStream();
            this.outputStream = socket.getOutputStream();
            return scalarTrue;
        } catch (java.net.ConnectException e) {
            getGlobalVariable("main::!").set(ErrnoVariable.ECONNREFUSED());
            return scalarUndef;
        } catch (IOException e) {
            // Perl 5's connect() returns undef on failure (not false).
            // IO::Socket::IP relies on `defined connect(...)` to detect failure.
            handleIOException(e, "connect operation failed");
            return scalarUndef;
        }
    }

    public RuntimeScalar connectUnix(String path) {
        if (socketChannel == null || protocolFamily != StandardProtocolFamily.UNIX) {
            throw new IllegalStateException("No Unix socket available to connect");
        }
        try {
            boolean connected = socketChannel.connect(UnixDomainSocketAddress.of(path));
            if (!connected) {
                getGlobalVariable("main::!").set(ErrnoVariable.EINPROGRESS());
                return scalarUndef;
            }
            return scalarTrue;
        } catch (java.net.ConnectException e) {
            getGlobalVariable("main::!").set(ErrnoVariable.ECONNREFUSED());
            return scalarUndef;
        } catch (IOException e) {
            handleIOException(e, "Unix connect operation failed");
            return scalarUndef;
        }
    }

    /**
     * Get the underlying java.net.Socket.
     * Used by IO::Socket::SSL to wrap the socket with SSLSocket.
     *
     * @return the underlying Socket, or null if not available
     */
    public Socket getSocket() {
        return this.socket;
    }

    /**
     * Replace the underlying socket and update I/O streams.
     * Used by IOSocketSSL to install an already-handshaken SSLSocket.
     *
     * @param newSocket the new socket (typically an SSLSocket)
     * @throws java.io.IOException if getting streams from the socket fails
     */
    public void replaceSocket(Socket newSocket) throws java.io.IOException {
        SelectableChannel selectChannel = this.socketChannel;
        if (selectChannel == null && this.socket != null) {
            selectChannel = this.socket.getChannel();
        }
        this.socket = newSocket;
        this.inputStream = newSocket.getInputStream();
        this.outputStream = newSocket.getOutputStream();
        this.sslSelectChannel = selectChannel;
        this.socketChannel = null; // NIO not usable after SSL wrapping
    }

    public boolean isTls() {
        return tlsTransport != null || socket instanceof SSLSocket;
    }

    public SSLSession tlsSession() {
        if (tlsTransport != null) {
            return tlsTransport.session();
        }
        return socket instanceof SSLSocket sslSocket ? sslSocket.getSession() : null;
    }

    public String tlsApplicationProtocol() {
        if (tlsTransport != null) {
            return tlsTransport.applicationProtocol();
        }
        return socket instanceof SSLSocket sslSocket ? sslSocket.getApplicationProtocol() : null;
    }

    public void installTls(SSLEngine engine, String peerIdentity) throws IOException {
        installTls(engine, peerIdentity, false);
    }

    public void installTls(SSLEngine engine, String peerIdentity, boolean ipCommonName) throws IOException {
        if (socketChannel == null || !socketChannel.isConnected() || isTls()) {
            throw new SSLException("TLS upgrade requires a connected TCP channel");
        }
        tlsTransport = new TlsSocketTransport(socketChannel, engine, peerIdentity, ipCommonName);
    }

    public int continueTls() throws IOException {
        if (tlsTransport == null) {
            return isTls() ? TlsSocketTransport.COMPLETE : 0;
        }
        int status = tlsTransport.handshake();
        if (status != TlsSocketTransport.COMPLETE) {
            setTlsRetry();
        }
        return status;
    }

    public boolean hasBufferedTlsRead() {
        return tlsTransport != null && tlsTransport.hasBufferedRead();
    }

    private void setTlsRetry() {
        getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
        getGlobalVariable("IO::Socket::SSL::SSL_ERROR").set(new RuntimeScalar(tlsTransport.want()));
    }

    /** Set the diagnostic and numeric status for a fatal IO::Socket::SSL error. */
    public static void setFatalTlsError(String message) {
        RuntimeScalar error = new RuntimeScalar();
        error.type = RuntimeScalarType.DUALVAR;
        error.value = new DualVar(new RuntimeScalar(-1), new RuntimeScalar(message));
        getGlobalVariable("IO::Socket::SSL::SSL_ERROR").set(error);
    }

    private RuntimeScalar handleTlsIOException(IOException e) {
        setFatalTlsError(e.toString());
        handleIOException(e, "TLS operation failed");
        return scalarUndef;
    }

    private int readTls(ByteBuffer buffer) throws IOException {
        int count = tlsTransport.read(buffer);
        if (count < 0) {
            isEOF = true;
        } else if (count == 0 && buffer.hasRemaining()) {
            setTlsRetry();
        }
        return count;
    }

    private int writeTls(byte[] bytes, boolean writeFully) throws IOException {
        ByteBuffer source = ByteBuffer.wrap(bytes);
        while (source.hasRemaining()) {
            if (tlsTransport.write(source) == 0) {
                setTlsRetry();
                return source.position() == 0 ? -1 : source.position();
            }
            if (!writeFully) {
                break;
            }
        }
        return source.position();
    }

    public int available() throws IOException {
        if (tlsTransport != null) {
            return tlsTransport.pending();
        }
        if (inputStream != null) {
            return inputStream.available();
        }
        return 0;
    }

    /**
     * Upgrade this socket to SSL/TLS by wrapping it with an SSLSocket.
     * After this call, all reads and writes go through the SSL layer.
     * Uses javax.net.ssl.SSLSocketFactory to create the SSL socket.
     *
     * @param host       the hostname for SNI (Server Name Indication)
     * @param port       the port number
     * @param sslContext the SSLContext to use (null for default)
     * @return true on success
     * @throws IOException if the SSL handshake fails
     */
    public boolean upgradeToSSL(String host, int port, javax.net.ssl.SSLContext sslContext) throws Exception {
        if (socket == null) {
            throw new IllegalStateException("No socket available to upgrade to SSL");
        }

        javax.net.ssl.SSLSocketFactory factory;
        if (sslContext != null) {
            factory = sslContext.getSocketFactory();
        } else {
            factory = (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
        }

        // Wrap the existing connected socket with SSL
        javax.net.ssl.SSLSocket sslSocket = (javax.net.ssl.SSLSocket) factory.createSocket(
                socket, host, port, true /* autoClose */);

        // Configure SNI
        javax.net.ssl.SSLParameters params = sslSocket.getSSLParameters();
        if (host != null && !host.isEmpty() && !host.matches("^[\\d.]+$") && !host.contains(":")) {
            // Only set SNI for hostnames, not IP addresses
            params.setServerNames(java.util.List.of(new javax.net.ssl.SNIHostName(host)));
        }
        // Enable endpoint identification for hostname verification
        params.setEndpointIdentificationAlgorithm("HTTPS");
        sslSocket.setSSLParameters(params);

        // Perform the TLS handshake
        sslSocket.startHandshake();

        SelectableChannel selectChannel = this.socketChannel;
        if (selectChannel == null && this.socket != null) {
            selectChannel = this.socket.getChannel();
        }

        // Replace socket and streams — all subsequent I/O goes through SSL
        this.socket = sslSocket;
        this.inputStream = sslSocket.getInputStream();
        this.outputStream = sslSocket.getOutputStream();
        // Keep the original channel only for select()/poll readiness.
        // Reads and writes must continue through the SSLSocket streams.
        this.sslSelectChannel = selectChannel;
        this.socketChannel = null;

        return true;
    }

    /**
     * Get the current blocking mode of the socket.
     *
     * @return true if blocking, false if non-blocking
     */
    public boolean isBlocking() {
        return blocking;
    }

    /**
     * Set the blocking mode of the socket.
     * Configures the underlying NIO channel for non-blocking I/O when available.
     *
     * @param newBlocking true for blocking, false for non-blocking
     */
    public void setBlocking(boolean newBlocking) {
        this.blocking = newBlocking;
        try {
            if (socketChannel != null) {
                socketChannel.configureBlocking(newBlocking);
                // When transitioning to blocking mode after a non-blocking connect,
                // finish pending connection and initialize streams if needed
                if (newBlocking && outputStream == null) {
                    if (socketChannel.isConnectionPending()) {
                        try {
                            socketChannel.finishConnect();
                        } catch (java.net.ConnectException e) {
                            // Propagate connection error to $!
                            getGlobalVariable("main::!").set(ErrnoVariable.ECONNREFUSED());
                            return;
                        }
                    }
                    if (socketChannel.isConnected()) {
                        initializeInternetSocketStreams();
                    }
                }
            }
            if (serverSocketChannel != null) {
                serverSocketChannel.configureBlocking(newBlocking);
            }
            if (datagramChannel != null) {
                datagramChannel.configureBlocking(newBlocking);
            }
        } catch (IOException e) {
            // Silently ignore — the blocking field still tracks the desired state
        }
    }

    /**
     * Get the socket error status (for SO_ERROR getsockopt).
     * For non-blocking connects, attempts to finish the connection and
     * returns the appropriate errno (0 if connected, error code otherwise).
     *
     * @return 0 if no error, errno value otherwise
     */
    public int getSocketError() {
        if (socketChannel != null && socketChannel.isOpen()) {
            try {
                if (socketChannel.isConnectionPending()) {
                    boolean finished = socketChannel.finishConnect();
                    if (finished) {
                        // Connection completed successfully
                        initializeInternetSocketStreams();
                        return 0;
                    }
                    // Still in progress
                    return ErrnoVariable.EINPROGRESS();
                }
                if (socketChannel.isConnected()) {
                    return 0;
                }
            } catch (java.net.ConnectException e) {
                return ErrnoVariable.ECONNREFUSED();
            } catch (java.net.SocketTimeoutException e) {
                return ErrnoVariable.ETIMEDOUT();
            } catch (IOException e) {
                return 5; // EIO
            }
        }
        return 0;
    }

    /**
     * Puts the socket into listening mode. If only a client socket exists
     * (from socket() builtin), converts it to a server socket first.
     *
     * @param backlog the maximum number of pending connections
     * @return a RuntimeScalar indicating success (true) or failure (false)
     */
    public RuntimeScalar listen(int backlog) {
        try {
            if (serverSocketChannel != null && protocolFamily == StandardProtocolFamily.UNIX) {
                return scalarTrue;
            }
            if (serverSocket == null) {
                // Convert from client socket to server socket.
                // Close the client socket/channel and create a ServerSocketChannel.
                // Get the actual bound address (with OS-assigned port) before closing.
                InetSocketAddress addr = null;
                if (socketChannel != null) {
                    try {
                        java.net.SocketAddress sa = socketChannel.getLocalAddress();
                        if (sa instanceof InetSocketAddress isa) addr = isa;
                    } catch (IOException ignored) {}
                }
                if (addr == null && socket != null) {
                    java.net.SocketAddress sa = socket.getLocalSocketAddress();
                    if (sa instanceof InetSocketAddress isa) addr = isa;
                }
                if (addr == null && this.boundAddress instanceof InetSocketAddress inetAddress) {
                    addr = inetAddress;
                }
                if (socketChannel != null) {
                    socketChannel.close();
                    socketChannel = null;
                }
                if (socket != null) {
                    socket.close();
                    socket = null;
                }

                // Create a new ServerSocketChannel and bind to the same address
                serverSocketChannel = protocolFamily != null
                        ? ServerSocketChannel.open(protocolFamily)
                        : ServerSocketChannel.open();
                // Transfer non-blocking mode from the original socket
                if (!blocking) {
                    serverSocketChannel.configureBlocking(false);
                }
                serverSocket = serverSocketChannel.socket();

                // Apply stored SO_REUSEADDR option if set
                String reuseKey = "1:2"; // SOL_SOCKET:SO_REUSEADDR
                if (socketOptions.containsKey(reuseKey) && socketOptions.get(reuseKey) != 0) {
                    serverSocket.setReuseAddress(true);
                }

                if (addr != null) {
                    serverSocket.bind(addr, backlog);
                } else {
                    // Not yet bound - will need to bind separately
                    // Store backlog for later use
                    serverSocket.bind(null, backlog);
                }
            } else {
                // Already a server socket - if not yet bound, bind now
                if (!serverSocket.isBound()) {
                    serverSocket.bind(this.boundAddress, backlog);
                }
                // If already bound, listen is already active from bind
            }
            return scalarTrue;
        } catch (IOException e) {
            handleIOException(e, "listen operation failed");
            return scalarFalse;
        }
    }

    /**
     * Accepts a connection on the server socket and returns a new SocketIO
     * for the accepted client connection.
     *
     * @return the SocketIO for the accepted connection, or null on failure
     */
    public SocketIO acceptConnection() {
        if (serverSocket == null && serverSocketChannel == null) {
            throw new IllegalStateException("No server socket available to accept connections");
        }
        try {
            // Prefer NIO channel accept — returns a SocketChannel that works with Selector
            if (serverSocketChannel != null) {
                SocketChannel clientChannel = serverSocketChannel.accept();
                if (clientChannel == null) {
                    return null; // non-blocking and no connection pending
                }
                return new SocketIO(clientChannel, protocolFamily,
                        org.perlonjava.runtime.perlmodule.Socket.SOCK_STREAM);
            }
            // Fallback to blocking accept
            Socket clientSocket = serverSocket.accept();
            return new SocketIO(clientSocket);
        } catch (IOException e) {
            handleIOException(e, "accept operation failed");
            return null;
        }
    }

    /**
     * Accepts a connection on the server socket and returns the remote address.
     *
     * @return a RuntimeScalar containing the remote address as a string, or false on failure
     */
    public RuntimeScalar accept() {
        if (serverSocket == null) {
            throw new IllegalStateException("No server socket available to accept connections");
        }
        try {
            Socket clientSocket = serverSocket.accept();
            InetSocketAddress remoteAddress = (InetSocketAddress) clientSocket.getRemoteSocketAddress();
            InetAddress inetAddress = remoteAddress.getAddress();
            int port = remoteAddress.getPort();

            // Convert to a string representation
            String addressString = inetAddress.getHostAddress() + ":" + port;
            return new RuntimeScalar(addressString);
        } catch (IOException e) {
            handleIOException(e, "accept operation failed");
            return scalarFalse;
        }
    }

    /**
     * Emulates Perl's fileno function by returning a unique identifier for the socket.
     *
     * @return a RuntimeScalar containing the hash code of the socket's channel, or undefined if unavailable
     */
    @Override
    public RuntimeScalar fileno() {
        // Return undef so RuntimeIO.fileno() assigns a proper small fd number
        // via the registry system, enabling select() bit-vector operations.
        return scalarUndef;
    }

    /**
     * Returns the NIO SelectableChannel for use with java.nio.channels.Selector.
     * For server sockets, returns the ServerSocketChannel (selectable for OP_ACCEPT).
     * For client sockets, returns the SocketChannel (selectable for OP_READ/OP_WRITE).
     *
     * @return the SelectableChannel, or null if not available
     */
    public SelectableChannel getSelectableChannel() {
        if (serverSocketChannel != null) {
            return serverSocketChannel;
        }
        if (socketChannel != null) {
            return socketChannel;
        }
        if (sslSelectChannel != null) {
            return sslSelectChannel;
        }
        if (datagramChannel != null) {
            return datagramChannel;
        }
        return null;
    }

    @Override
    public RuntimeScalar doRead(int maxBytes, Charset charset) {
        if (tlsTransport != null) {
            if (decoderHelper == null) {
                decoderHelper = new CharsetDecoderHelper();
            }
            ByteBuffer buffer = ByteBuffer.allocate(maxBytes);
            try {
                String text;
                do {
                    buffer.clear();
                    int count = readTls(buffer);
                    if (count == 0 && maxBytes > 0) {
                        return scalarUndef;
                    }
                    text = decoderHelper.decode(buffer.array(), count, charset);
                } while (decoderHelper.needsMoreData() && !isEOF && maxBytes > 0);
                return new RuntimeScalar(text);
            } catch (IOException e) {
                return handleTlsIOException(e);
            }
        }
        try {
            // SocketChannel-backed handles, including socketpair() sockets,
            // may not have Java stream wrappers. Readline still needs to work
            // on them because IO::Socket exposes getline() for sockets.
            if (socketChannel != null) {
                if (!ensureConnected()) {
                    getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                    return scalarUndef;
                }

                java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(maxBytes);
                int bytesRead = socketChannel.read(buf);
                if (bytesRead == -1) {
                    isEOF = true;
                    return new RuntimeScalar("");
                }
                if (bytesRead == 0) {
                    getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                    return new RuntimeScalar("");
                }

                byte[] buffer = new byte[bytesRead];
                buf.flip();
                buf.get(buffer);

                if (decoderHelper == null) {
                    decoderHelper = new CharsetDecoderHelper();
                }
                String decoded = decoderHelper.decode(buffer, bytesRead, charset);
                return new RuntimeScalar(decoded);
            }

            if (inputStream != null) {
                if (decoderHelper == null) {
                    decoderHelper = new CharsetDecoderHelper();
                }

                StringBuilder result = new StringBuilder();

                // Keep reading while we need more data for multi-byte sequences
                do {
                    byte[] buffer = new byte[maxBytes];
                    int bytesRead = inputStream.read(buffer);

                    if (bytesRead == -1) {
                        isEOF = true;
                        // Decode any remaining bytes on EOF
                        String decoded = decoderHelper.decode(buffer, bytesRead, charset);
                        if (!decoded.isEmpty()) {
                            result.append(decoded);
                        }
                        break;
                    }

                    String decoded = decoderHelper.decode(buffer, bytesRead, charset);
                    result.append(decoded);

                    // Continue if we need more data to decode a complete character
                } while (decoderHelper.needsMoreData() && !isEOF);

                return new RuntimeScalar(result.toString());
            }
            throw new IllegalStateException("No input stream available");
        } catch (IOException e) {
            return handleIOException(e, "read operation failed");
        }
    }

    /**
     * Writes data to the socket.
     *
     * @param string the data to be written to the socket
     * @return a RuntimeScalar indicating success (true) or failure (false)
     */
    @Override
    public RuntimeScalar write(String string) {
        if (tlsTransport != null && isBlocking()) {
            byte[] data = string.getBytes(StandardCharsets.ISO_8859_1);
            try {
                return writeTls(data, true) == data.length ? scalarTrue : scalarFalse;
            } catch (IOException e) {
                handleTlsIOException(e);
                return scalarFalse;
            }
        }
        return writeSome(string) > 0 ? scalarTrue : scalarFalse;
    }

    @Override
    public int writeSome(String string) {
        var data = string.getBytes(StandardCharsets.ISO_8859_1);
        if (tlsTransport != null) {
            try {
                return writeTls(data, false);
            } catch (IOException e) {
                handleTlsIOException(e);
                return -1;
            }
        }
        try {
            // Ensure non-blocking connect has completed before writing
            if (!ensureConnected()) {
                getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                return -1;
            }
            if (hasClosedStreamPeer()) {
                getGlobalVariable("main::!").set(ErrnoVariable.EPIPE());
                return -1;
            }
            if (data.length == 0) {
                return 0;
            }

            // Use channel-based I/O for non-blocking sockets to avoid
            // IllegalBlockingModeException from stream-based I/O,
            // and also when outputStream is not available (NIO-created sockets)
            if (socketChannel != null && (!blocking || outputStream == null)) {
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data);
                int written = socketChannel.write(buf);
                if (written == 0) {
                    // Would block — set EWOULDBLOCK
                    getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                    return -1;
                }
                return written;
            }

            if (outputStream != null) {
                outputStream.write(data);
                return data.length;
            }
            throw new IllegalStateException("No output stream available");
        } catch (IOException e) {
            handleIOException(e, "write operation failed");
            return -1;
        }
    }

    /**
     * Flushes the output stream of the socket.
     *
     * @return a RuntimeScalar indicating success (true) or failure (false)
     */
    @Override
    public RuntimeScalar flush() {
        if (tlsTransport != null) {
            // TLS writes already flush ciphertext before acknowledging it.
            return scalarTrue;
        }
        try {
            if (outputStream != null) {
                outputStream.flush();
                return scalarTrue;
            }
            return scalarFalse;
        } catch (IOException e) {
            return handleIOException(e, "flush operation failed");
        }
    }

    /**
     * Ensures that a non-blocking connection has completed before attempting I/O.
     * In Java NIO, after a non-blocking connect(), you must call finishConnect()
     * before reading or writing. select() reports OP_CONNECT readiness but
     * deliberately doesn't call finishConnect() (to support IO::Socket's
     * reconnect-based workflow). Other code paths (Net::HTTP::NB, etc.) write
     * directly after select, so we finishConnect() lazily here.
     *
     * @return true if the connection is ready for I/O, false if still pending
     * @throws IOException if the connection failed
     */
    private boolean ensureConnected() throws IOException {
        if (socketChannel != null && socketChannel.isConnectionPending()) {
            boolean finished = socketChannel.finishConnect();
            if (finished) {
                initializeInternetSocketStreams();
                return true;
            }
            return false; // still pending
        }
        return true; // already connected or no pending connection
    }

    /**
     * Low-level read from the socket (sysread equivalent).
     * Reads raw bytes without buffering, suitable for use by HTTP::Daemon and similar.
     *
     * @param length maximum number of bytes to read
     * @return RuntimeScalar containing the bytes read, empty string at EOF, or undef on error
     */
    @Override
    public RuntimeScalar sysread(int length) {
        if (tlsTransport != null) {
            ByteBuffer buffer = ByteBuffer.allocate(length);
            try {
                int count = readTls(buffer);
                if (count == 0 && length > 0) {
                    return scalarUndef;
                }
                return new RuntimeScalar(java.util.Arrays.copyOf(buffer.array(), Math.max(count, 0)));
            } catch (IOException e) {
                return handleTlsIOException(e);
            }
        }
        try {
            // Ensure non-blocking connect has completed before reading
            if (!ensureConnected()) {
                getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                return scalarUndef;
            }

            if (datagramChannel != null) {
                if (datagramErrorPending) {
                    return consumeDatagramConnectionRefused();
                }
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(length);
                lastReceivedFrom = datagramChannel.receive(buf);
                if (lastReceivedFrom == null) {
                    getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                    return scalarUndef;
                }
                buf.flip();
                byte[] result = new byte[buf.remaining()];
                buf.get(result);
                return new RuntimeScalar(result);
            }

            // Use channel-based I/O for non-blocking sockets to avoid
            // IllegalBlockingModeException from stream-based I/O.
            // Also use channel I/O when inputStream is not available
            // (e.g., accepted sockets used with select/NIO).
            if (socketChannel != null && (!blocking || inputStream == null)) {
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(length);
                int bytesRead = socketChannel.read(buf);
                if (bytesRead == -1) {
                    isEOF = true;
                    return new RuntimeScalar("");
                }
                if (bytesRead == 0) {
                    // Would block — set EWOULDBLOCK
                    getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN()); // EAGAIN/EWOULDBLOCK
                    return scalarUndef;
                }
                byte[] result = new byte[bytesRead];
                buf.flip();
                buf.get(result);
                return new RuntimeScalar(result);
            }

            if (inputStream != null) {
                int readLength = length;
                if (socket instanceof javax.net.ssl.SSLSocket) {
                    int pending = inputStream.available();
                    if (pending > 0 && pending < readLength) {
                        readLength = pending;
                    }
                }
                byte[] buffer = new byte[readLength];
                int bytesRead = inputStream.read(buffer);
                if (bytesRead == -1) {
                    isEOF = true;
                    return new RuntimeScalar("");
                }
                byte[] result = new byte[bytesRead];
                System.arraycopy(buffer, 0, result, 0, bytesRead);
                return new RuntimeScalar(result);
            }
            throw new IllegalStateException("No input stream available");
        } catch (PortUnreachableException e) {
            return consumeDatagramConnectionRefused();
        } catch (IOException e) {
            return handleIOException(e, "sysread operation failed");
        }
    }

    /**
     * Low-level write to the socket (syswrite equivalent).
     * Writes raw bytes without buffering.
     *
     * @param data the data to write
     * @return RuntimeScalar containing the number of bytes written, or undef on error
     */
    @Override
    public RuntimeScalar syswrite(String data) {
        try {
            // Ensure non-blocking connect has completed before writing
            if (!ensureConnected()) {
                getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                return scalarUndef;
            }
            if (hasClosedStreamPeer()) {
                getGlobalVariable("main::!").set(ErrnoVariable.EPIPE());
                return scalarUndef;
            }

            byte[] bytes = new byte[data.length()];
            for (int i = 0; i < data.length(); i++) {
                bytes[i] = (byte) (data.charAt(i) & 0xFF);
            }
            // A zero-length syswrite is a successful no-op, not EAGAIN.
            // IO::Async uses this result to retire empty producer markers.
            if (bytes.length == 0) {
                return new RuntimeScalar(0);
            }

            if (tlsTransport != null) {
                int count = writeTls(bytes, false);
                return count < 0 ? scalarUndef : new RuntimeScalar(count);
            }

            if (datagramChannel != null) {
                if (hasClosedDatagramPeer()) {
                    datagramErrorPending = true;
                    return new RuntimeScalar(bytes.length);
                }
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(bytes);
                int written = datagramChannel.write(buf);
                if (written == 0) {
                    getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                    return scalarUndef;
                }
                return new RuntimeScalar(written);
            }

            // Use channel-based I/O for non-blocking sockets to avoid
            // IllegalBlockingModeException from stream-based I/O,
            // and also when outputStream is not available (NIO-created sockets)
            if (socketChannel != null && (!blocking || outputStream == null)) {
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(bytes);
                int written = socketChannel.write(buf);
                if (written == 0) {
                    // Would block — set EWOULDBLOCK
                    getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN()); // EAGAIN/EWOULDBLOCK
                    return scalarUndef;
                }
                return new RuntimeScalar(written);
            }

            if (outputStream != null) {
                outputStream.write(bytes);
                outputStream.flush();
                return new RuntimeScalar(bytes.length);
            }
            throw new IllegalStateException("No output stream available");
        } catch (PortUnreachableException e) {
            datagramErrorPending = true;
            return new RuntimeScalar(data.length());
        } catch (IOException e) {
            if (tlsTransport != null) {
                return handleTlsIOException(e);
            }
            handleIOException(e, "syswrite operation failed");
            return scalarUndef;
        }
    }

    /**
     * Checks if the end-of-file (EOF) has been reached on the input stream.
     *
     * @return a RuntimeScalar indicating EOF (true) or not (false)
     */
    @Override
    public RuntimeScalar eof() {
        return isEOF ? scalarTrue : scalarFalse;
    }

    /**
     * Shuts down one or both directions of a connected stream socket without
     * closing its descriptor.  This is the socket-level half-close used by
     * protocols that must send EOF after a response while retaining the handle
     * briefly for event-loop cleanup.
     *
     * @param how 0 for input, 1 for output, or 2 for both directions
     * @return a Perl true value on success, false with {@code $!} set otherwise
     */
    public RuntimeScalar shutdown(int how) {
        try {
            if (tlsTransport != null && (how == 0 || how == 1 || how == 2)) {
                if (how != 0) {
                    if (!tlsTransport.closeOutbound()) {
                        setTlsRetry();
                        return scalarFalse;
                    }
                    socketChannel.shutdownOutput();
                }
                if (how != 1) {
                    tlsTransport.closeInput();
                }
                return scalarTrue;
            }
            if (socketChannel != null) {
                switch (how) {
                    case 0 -> socketChannel.shutdownInput();
                    case 1 -> socketChannel.shutdownOutput();
                    case 2 -> {
                        socketChannel.shutdownInput();
                        socketChannel.shutdownOutput();
                    }
                    default -> {
                        getGlobalVariable("main::!").set("Invalid shutdown mode");
                        return scalarFalse;
                    }
                }
                return scalarTrue;
            }
            if (socket != null) {
                switch (how) {
                    case 0 -> socket.shutdownInput();
                    case 1 -> socket.shutdownOutput();
                    case 2 -> {
                        socket.shutdownInput();
                        socket.shutdownOutput();
                    }
                    default -> {
                        getGlobalVariable("main::!").set("Invalid shutdown mode");
                        return scalarFalse;
                    }
                }
                return scalarTrue;
            }
            getGlobalVariable("main::!").set("Not a connected stream socket");
            return scalarFalse;
        } catch (IOException e) {
            return handleIOException(e, "shutdown operation failed");
        }
    }

    /**
     * Closes the socket or server socket, releasing any associated resources.
     *
     * @return a RuntimeScalar indicating success (true) or failure (false)
     */
    @Override
    public RuntimeScalar close() {
        try {
            closed = true;
            if (tlsTransport != null) {
                try {
                    tlsTransport.closeOutbound();
                } finally {
                    socketChannel.close();
                    tlsTransport = null;
                }
            }
            if (socket != null) {
                socket.close();
                socket = null;
            }
            if (socketChannel != null) {
                socketChannel.close();
                socketChannel = null;
            }
            sslSelectChannel = null;
            if (serverSocket != null) {
                serverSocket.close();
                serverSocket = null;
            }
            if (serverSocketChannel != null) {
                serverSocketChannel.close();
                serverSocketChannel = null;
            }
            if (datagramChannel != null) {
                datagramChannel.close();
                datagramChannel = null;
            }
            return scalarTrue;
        } catch (IOException e) {
            return handleIOException(e, "close operation failed");
        }
    }

    /**
     * Get the local socket address (getsockname equivalent)
     * Returns a packed sockaddr_in structure
     */
    public RuntimeScalar getsockname() {
        try {
            if (socketChannel != null
                    && socketChannel.getLocalAddress() instanceof UnixDomainSocketAddress unixAddress) {
                return packSockaddrUn(unixAddress);
            }
            if (serverSocketChannel != null
                    && serverSocketChannel.getLocalAddress() instanceof UnixDomainSocketAddress unixAddress) {
                return packSockaddrUn(unixAddress);
            }
            InetSocketAddress localAddress = null;

            if (datagramChannel != null && datagramChannel.getLocalAddress() instanceof InetSocketAddress) {
                localAddress = (InetSocketAddress) datagramChannel.getLocalAddress();
            } else if (socketChannel != null && socketChannel.getLocalAddress() instanceof InetSocketAddress) {
                localAddress = (InetSocketAddress) socketChannel.getLocalAddress();
            } else if (socket != null && socket.getLocalSocketAddress() instanceof InetSocketAddress) {
                localAddress = (InetSocketAddress) socket.getLocalSocketAddress();
            } else if (serverSocket != null && serverSocket.getLocalSocketAddress() instanceof InetSocketAddress) {
                localAddress = (InetSocketAddress) serverSocket.getLocalSocketAddress();
            }

            if (localAddress != null) {
                return packSockaddrIn(localAddress);
            }

            return scalarUndef;
        } catch (Exception e) {
            return scalarUndef;
        }
    }

    /**
     * Get the remote socket address (getpeername equivalent)
     * Returns a packed sockaddr_in structure
     */
    public RuntimeScalar getpeername() {
        try {
            // A non-blocking connect is only finalized in Java after
            // finishConnect(). POSIX callers commonly wait for write readiness
            // and then use getpeername() to distinguish success from failure
            // (AnyEvent::Socket does exactly this), so complete the pending
            // connection at this observation point just as read/write do.
            if (!ensureConnected()) {
                getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
                return scalarUndef;
            }
            if (socketChannel != null
                    && socketChannel.getRemoteAddress() instanceof UnixDomainSocketAddress unixAddress) {
                return packSockaddrUn(unixAddress);
            }
            if (datagramChannel != null && datagramChannel.getRemoteAddress() instanceof InetSocketAddress remoteAddress) {
                return packSockaddrIn(remoteAddress);
            }
            if (socketChannel != null && socketChannel.getRemoteAddress() instanceof InetSocketAddress remoteAddress) {
                return packSockaddrIn(remoteAddress);
            }
            if (socket != null && socket.getRemoteSocketAddress() instanceof InetSocketAddress remoteAddress) {
                return packSockaddrIn(remoteAddress);
            }

            return scalarUndef;
        } catch (Exception e) {
            return scalarUndef;
        }
    }

    /**
     * Pack an InetSocketAddress into a Perl-compatible sockaddr_in structure
     * Format: 2 bytes family (AF_INET=2), 2 bytes port (network order), 4 bytes IP, 8 bytes padding
     */
    private RuntimeScalar packSockaddrIn(InetSocketAddress address) {
        try {
            byte[] ipBytes = address.getAddress().getAddress();
            if (ipBytes.length == 16) {
                byte[] sockaddr = new byte[28];
                sockaddr[0] = 0;
                sockaddr[1] = (byte) org.perlonjava.runtime.perlmodule.Socket.AF_INET6;

                int port = address.getPort();
                sockaddr[2] = (byte) ((port >> 8) & 0xFF);
                sockaddr[3] = (byte) (port & 0xFF);
                System.arraycopy(ipBytes, 0, sockaddr, 8, 16);

                int scopeId = address.getAddress() instanceof Inet6Address inet6
                        ? inet6.getScopeId()
                        : 0;
                sockaddr[24] = (byte) ((scopeId >> 24) & 0xFF);
                sockaddr[25] = (byte) ((scopeId >> 16) & 0xFF);
                sockaddr[26] = (byte) ((scopeId >> 8) & 0xFF);
                sockaddr[27] = (byte) (scopeId & 0xFF);
                return new RuntimeScalar(new String(sockaddr, StandardCharsets.ISO_8859_1));
            }

            byte[] sockaddr = new byte[16];
            sockaddr[0] = 0;
            sockaddr[1] = (byte) org.perlonjava.runtime.perlmodule.Socket.AF_INET;
            int port = address.getPort();
            sockaddr[2] = (byte) ((port >> 8) & 0xFF);
            sockaddr[3] = (byte) (port & 0xFF);
            System.arraycopy(ipBytes, 0, sockaddr, 4, 4);

            return new RuntimeScalar(new String(sockaddr, StandardCharsets.ISO_8859_1));
        } catch (Exception e) {
            return scalarUndef;
        }
    }

    private RuntimeScalar packSockaddrUn(UnixDomainSocketAddress address) {
        byte[] path = address.getPath().toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] sockaddr = new byte[Math.max(3, path.length + 3)];
        sockaddr[0] = 0;
        sockaddr[1] = (byte) org.perlonjava.runtime.perlmodule.Socket.AF_UNIX;
        System.arraycopy(path, 0, sockaddr, 2, path.length);
        return new RuntimeScalar(new String(sockaddr, StandardCharsets.ISO_8859_1));
    }

    /**
     * Check if this is a datagram (UDP) socket.
     */
    public boolean isDatagramSocket() {
        return datagramChannel != null;
    }

    /**
     * Send a datagram to a specific address.
     *
     * @param data    the data to send
     * @param target  the destination address
     * @return number of bytes sent, or -1 on error
     */
    public int sendTo(byte[] data, SocketAddress target) throws IOException {
        if (datagramChannel == null) {
            throw new IllegalStateException("Not a datagram socket");
        }
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data);
        return datagramChannel.send(buf, target);
    }

    /**
     * Send a datagram on a connected UDP socket.
     *
     * @param data the data to send
     * @return number of bytes sent
     */
    public int sendDatagram(byte[] data) throws IOException {
        if (datagramChannel == null) {
            throw new IllegalStateException("Not a datagram socket");
        }
        if (hasClosedDatagramPeer()) {
            datagramErrorPending = true;
            return data.length;
        }
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data);
        return datagramChannel.write(buf);
    }

    /**
     * Receive a datagram. Stores the sender address accessible via getLastReceivedFrom().
     *
     * @param maxLength maximum number of bytes to receive
     * @return the received data as a byte array, or null on error
     */
    public byte[] recvFrom(int maxLength) throws IOException {
        return recvFrom(maxLength, false);
    }

    public byte[] recvFrom(int maxLength, boolean peek) throws IOException {
        if (datagramChannel == null) {
            throw new IllegalStateException("Not a datagram socket");
        }
        if (datagramErrorPending) {
            consumeDatagramConnectionRefused();
            return null;
        }
        if (peekedDatagram != null) {
            lastReceivedFrom = peekedDatagramFrom;
            byte[] data = copyDatagramPrefix(peekedDatagram, maxLength);
            if (!peek) {
                peekedDatagram = null;
                peekedDatagramFrom = null;
            }
            return data;
        }
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(maxLength);
        try {
            lastReceivedFrom = datagramChannel.receive(buf);
        } catch (PortUnreachableException e) {
            consumeDatagramConnectionRefused();
            return null;
        }
        if (lastReceivedFrom == null) {
            getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
            return null;
        }
        buf.flip();
        byte[] data = new byte[buf.remaining()];
        buf.get(data);
        if (peek) {
            peekedDatagram = data;
            peekedDatagramFrom = lastReceivedFrom;
        }
        return data;
    }

    private byte[] copyDatagramPrefix(byte[] data, int maxLength) {
        int length = Math.min(maxLength, data.length);
        byte[] result = new byte[length];
        System.arraycopy(data, 0, result, 0, length);
        return result;
    }

    /**
     * Get the sender address from the last recvFrom() call.
     * Returns a packed sockaddr_in structure suitable for Perl.
     */
    public RuntimeScalar getLastReceivedFrom() {
        if (lastReceivedFrom instanceof InetSocketAddress addr) {
            return packSockaddrIn(addr);
        }
        return scalarUndef;
    }

    /**
     * Get the DatagramChannel for select() support.
     */
    public DatagramChannel getDatagramChannel() {
        return datagramChannel;
    }

    /**
     * Sets a socket option value using Java's native socket option support.
     * This provides better IPv4/IPv6 compatibility and proper socket handling.
     *
     * @param level   the socket level (e.g., SOL_SOCKET)
     * @param optname the option name (e.g., SO_REUSEADDR)
     * @param value   the option value
     * @return true if the option was set successfully, false otherwise
     */
    public boolean setSocketOption(int level, int optname, int value) {
        if (level == org.perlonjava.runtime.perlmodule.Socket.SOL_SOCKET
                && optname == org.perlonjava.runtime.perlmodule.Socket.SO_LINGER) {
            try {
                if (socketChannel != null) {
                    socketChannel.setOption(StandardSocketOptions.SO_LINGER, value);
                    return true;
                }
                if (socket != null) {
                    socket.setSoLinger(value >= 0, Math.max(value, 0));
                    return true;
                }
                return false;
            } catch (Exception e) {
                return false;
            }
        }
        try {
            // Try to use Java's native socket option support first
            SocketOption<?> javaOption = mapToJavaSocketOption(level, optname);
            if (javaOption != null && socketChannel != null) {
                if (javaOption == StandardSocketOptions.SO_REUSEADDR) {
                    socketChannel.setOption(StandardSocketOptions.SO_REUSEADDR, value != 0);
                    return true;
                } else if (javaOption == StandardSocketOptions.SO_KEEPALIVE) {
                    socketChannel.setOption(StandardSocketOptions.SO_KEEPALIVE, value != 0);
                    return true;
                } else if (javaOption == StandardSocketOptions.TCP_NODELAY) {
                    socketChannel.setOption(StandardSocketOptions.TCP_NODELAY, value != 0);
                    return true;
                } else if (javaOption == StandardSocketOptions.SO_RCVBUF) {
                    socketChannel.setOption(StandardSocketOptions.SO_RCVBUF, value);
                    return true;
                } else if (javaOption == StandardSocketOptions.SO_SNDBUF) {
                    socketChannel.setOption(StandardSocketOptions.SO_SNDBUF, value);
                    return true;
                }
            }

            // Fall back to manual storage for unsupported options
            String key = level + ":" + optname;
            socketOptions.put(key, value);
            return true;
        } catch (Exception e) {
            // Fall back to manual storage
            String key = level + ":" + optname;
            socketOptions.put(key, value);
            return true;
        }
    }

    /**
     * Gets a socket option value using Java's native socket option support.
     * This provides better IPv4/IPv6 compatibility and proper socket handling.
     *
     * @param level   the socket level (e.g., SOL_SOCKET)
     * @param optname the option name (e.g., SO_REUSEADDR)
     * @return the option value, or 0 if not set
     */
    public int getSocketOption(int level, int optname) {
        if (level == org.perlonjava.runtime.perlmodule.Socket.SOL_SOCKET) {
            if (optname == org.perlonjava.runtime.perlmodule.Socket.SO_TYPE) {
                return socketType;
            }
            if (optname == org.perlonjava.runtime.perlmodule.Socket.SO_ACCEPTCONN) {
                if (serverSocket != null) {
                    return serverSocket.isBound() && !serverSocket.isClosed() ? 1 : 0;
                }
                return serverSocketChannel != null && serverSocketChannel.isOpen() ? 1 : 0;
            }
        }

        try {
            // Try to use Java's native socket option support first
            SocketOption<?> javaOption = mapToJavaSocketOption(level, optname);
            if (javaOption != null && socketChannel != null) {
                if (javaOption == StandardSocketOptions.SO_REUSEADDR) {
                    Boolean value = socketChannel.getOption(StandardSocketOptions.SO_REUSEADDR);
                    return value != null && value ? 1 : 0;
                } else if (javaOption == StandardSocketOptions.SO_KEEPALIVE) {
                    Boolean value = socketChannel.getOption(StandardSocketOptions.SO_KEEPALIVE);
                    return value != null && value ? 1 : 0;
                } else if (javaOption == StandardSocketOptions.TCP_NODELAY) {
                    Boolean value = socketChannel.getOption(StandardSocketOptions.TCP_NODELAY);
                    return value != null && value ? 1 : 0;
                } else if (javaOption == StandardSocketOptions.SO_RCVBUF) {
                    Integer value = socketChannel.getOption(StandardSocketOptions.SO_RCVBUF);
                    return value != null ? value : 0;
                } else if (javaOption == StandardSocketOptions.SO_SNDBUF) {
                    Integer value = socketChannel.getOption(StandardSocketOptions.SO_SNDBUF);
                    return value != null ? value : 0;
                } else if (javaOption == StandardSocketOptions.SO_LINGER) {
                    Integer value = socketChannel.getOption(StandardSocketOptions.SO_LINGER);
                    return value != null ? value : -1;
                }
            }
            if (javaOption == StandardSocketOptions.SO_LINGER && socket != null) {
                return socket.getSoLinger();
            }
        } catch (Exception e) {
            // Fall back to manual storage
        }

        // Fall back to manual storage for unsupported options
        String key = level + ":" + optname;
        return socketOptions.getOrDefault(key, 0);
    }

    /**
     * Maps Perl socket option constants to Java StandardSocketOptions.
     * This enables native Java socket option handling with IPv4/IPv6 support.
     *
     * @param level   the protocol level
     * @param optname the option name
     * @return the corresponding Java SocketOption, or null if not supported
     */
    private SocketOption<?> mapToJavaSocketOption(int level, int optname) {
        if (level == org.perlonjava.runtime.perlmodule.Socket.SOL_SOCKET) {
            if (optname == org.perlonjava.runtime.perlmodule.Socket.SO_REUSEADDR) return StandardSocketOptions.SO_REUSEADDR;
            if (optname == org.perlonjava.runtime.perlmodule.Socket.SO_KEEPALIVE) return StandardSocketOptions.SO_KEEPALIVE;
            if (optname == org.perlonjava.runtime.perlmodule.Socket.SO_LINGER) return StandardSocketOptions.SO_LINGER;
            if (optname == org.perlonjava.runtime.perlmodule.Socket.SO_RCVBUF) return StandardSocketOptions.SO_RCVBUF;
            if (optname == org.perlonjava.runtime.perlmodule.Socket.SO_SNDBUF) return StandardSocketOptions.SO_SNDBUF;
        } else if (level == org.perlonjava.runtime.perlmodule.Socket.IPPROTO_TCP) {
            if (optname == org.perlonjava.runtime.perlmodule.Socket.TCP_NODELAY) return StandardSocketOptions.TCP_NODELAY;
        }
        return null;
    }
}
