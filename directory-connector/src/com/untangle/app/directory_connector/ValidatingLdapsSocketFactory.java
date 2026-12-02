/**
 * JNDI socket factory for scoped, fail-closed Directory Connector PKI connections.
 */
package com.untangle.app.directory_connector;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import javax.net.SocketFactory;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Public only because JNDI discovers getDefault() reflectively; never supplies a default policy. */
public final class ValidatingLdapsSocketFactory extends SSLSocketFactory
{
    private static final int TIMEOUT = 30000;
    private static final ThreadLocal<ValidatingLdapsSocketFactory> CURRENT = new ThreadLocal<>();
    private final LdapsConnectionPolicy policy;

    /**
     * Construct a factory with an immutable adapter policy.
     *
     * @param policy The required policy.
     */
    private ValidatingLdapsSocketFactory(LdapsConnectionPolicy policy) { this.policy = policy; }

    /**
     * Obtain only the factory installed for the current synchronous JNDI operation.
     *
     * @return The scoped validating factory.
     */
    public static SocketFactory getDefault()
    {
        ValidatingLdapsSocketFactory factory = CURRENT.get();
        if (factory == null) throw new IllegalStateException(new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE));
        return factory;
    }

    /**
     * Scope factory discovery to construction of one nonpooled JNDI context.
     *
     * @param policy Required adapter policy.
     * @return A scope to close in all success and failure paths.
     * @throws LdapsFailure If the policy is absent.
     */
    static Scope use(LdapsConnectionPolicy policy) throws LdapsFailure
    {
        if (policy == null) throw new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE);
        return new Scope(new ValidatingLdapsSocketFactory(policy));
    }

    /** Restore a nested scope or remove the thread-local completely. */
    static final class Scope implements AutoCloseable
    {
        private final ValidatingLdapsSocketFactory previous;

        /**
         * Install the factory for this thread.
         *
         * @param factory Factory for this synchronous operation.
         */
        private Scope(ValidatingLdapsSocketFactory factory)
        {
            previous = CURRENT.get();
            CURRENT.set(factory);
        }

        /** Clear the operation's scoped factory on every exit. */
        @Override public void close()
        {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    /** @return The policy context's default cipher suites. */
    @Override public String[] getDefaultCipherSuites() { return policy.sockets().getDefaultCipherSuites(); }
    /** @return The policy context's supported cipher suites. */
    @Override public String[] getSupportedCipherSuites() { return policy.sockets().getSupportedCipherSuites(); }

    /**
     * Support JNDI's no-argument socket followed by connect(address, timeout).
     * No raw input or output stream is exposed before TLS validation.
     *
     * @return A deferred TLS socket retaining the configured identity through DNS resolution.
     */
    @Override public Socket createSocket() { return new ConnectingSocket(policy); }

    /**
     * Connect to a backend while retaining the configured TLS identity.
     *
     * @param host Backend address to connect to.
     * @param port Directory port.
     * @return A TLS socket that authenticates before exposing its session or streams.
     * @throws IOException If connect or TLS setup fails.
     */
    @Override public Socket createSocket(String host, int port) throws IOException
    {
        return connect(new InetSocketAddress(host, port), null);
    }

    /**
     * Connect without converting the configured identity to an IP or reverse-DNS name.
     *
     * @param host Resolved backend address.
     * @param port Directory port.
     * @return A TLS socket that authenticates before exposing its session or streams.
     * @throws IOException If connect or TLS setup fails.
     */
    @Override public Socket createSocket(InetAddress host, int port) throws IOException
    {
        return connect(new InetSocketAddress(host, port), null);
    }

    /**
     * Connect with a specified local binding and the configured TLS identity.
     *
     * @param host Backend address.
     * @param port Directory port.
     * @param local Local address.
     * @param localPort Local port.
     * @return A TLS socket that authenticates before exposing its session or streams.
     * @throws IOException If bind, connect or TLS setup fails.
     */
    @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException
    {
        return connect(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
    }

    /**
     * Connect to a resolved backend with a specified local binding.
     *
     * @param host Resolved backend address.
     * @param port Directory port.
     * @param local Local address.
     * @param localPort Local port.
     * @return A TLS socket that authenticates before exposing its session or streams.
     * @throws IOException If bind, connect or TLS setup fails.
     */
    @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException
    {
        return connect(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
    }

    /**
     * Layer TLS over a connected socket; the host argument cannot replace the policy identity.
     *
     * @param socket Connected TCP transport.
     * @param host Backend label supplied by the caller.
     * @param port Directory port.
     * @param autoClose Whether normal TLS close owns the underlying transport.
     * @return A TLS socket that authenticates before exposing its session or streams.
     * @throws IOException If setup fails, after closing the transport.
     */
    @Override public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException
    {
        ConnectingSocket connecting = new ConnectingSocket(policy, socket);
        connecting.tls = layer(policy, socket, port, autoClose, connecting.parameters);
        return connecting;
    }

    /**
     * Reject the server-side consumed-input overload rather than returning a raw socket.
     *
     * @param socket Transport to close on rejection.
     * @param consumed Previously consumed input.
     * @param autoClose Requested normal-close ownership.
     * @return No socket; this overload always fails.
     * @throws IOException Always, because this is a client-only factory.
     */
    @Override public Socket createSocket(Socket socket, InputStream consumed, boolean autoClose) throws IOException
    {
        socket.close();
        throw new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE);
    }

    /**
     * Bind and connect a deferred TLS socket, closing it after any setup failure.
     *
     * @param remote Backend destination.
     * @param local Optional local binding.
     * @return A TLS socket that authenticates before exposing its session or streams.
     * @throws IOException If bind, connect or TLS setup fails.
     */
    private Socket connect(SocketAddress remote, SocketAddress local) throws IOException
    {
        Socket socket = createSocket();
        try {
            if (local != null) socket.bind(local);
            socket.connect(remote, TIMEOUT);
            return socket;
        } catch (IOException | RuntimeException e) {
            try { socket.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    /**
     * Use JSSE's explicit peer-host layer to preserve identity through every backend-address path.
     * The facade completes TLS authentication before exposing the session or streams.
     *
     * @param policy Record-specific trust and identity.
     * @param transport Connected TCP transport.
     * @param port Directory port.
     * @param autoClose Normal-close ownership.
     * @param parameters TLS options to apply with mandatory identity checks.
     * @return A configured TLS socket awaiting its first handshake.
     * @throws IOException If TLS setup fails; both layers are closed.
     */
    private static SSLSocket layer(LdapsConnectionPolicy policy, Socket transport, int port, boolean autoClose,
                                   SSLParameters parameters) throws IOException
    {
        SSLSocket tls = null;
        try {
            if (!transport.isConnected() || port != policy.port()) throw new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE);
            tls = (SSLSocket) policy.sockets().createSocket(transport, policy.host(), port, autoClose);
            tls.setUseClientMode(true);
            parameters.setEndpointIdentificationAlgorithm("LDAPS");
            parameters.setServerNames(policy.parameters().getServerNames());
            tls.setSSLParameters(parameters);
            return tls;
        } catch (IOException | RuntimeException e) {
            if (tls != null) try { tls.close(); } catch (IOException ignored) { }
            try { transport.close(); } catch (IOException ignored) { }
            throw LdapsFailure.classify(e);
        }
    }

    /** Defer the JSSE layer until connect supplies an address, preserving the configured peer host. */
    private static final class ConnectingSocket extends SSLSocket
    {
        private final LdapsConnectionPolicy policy;
        private final Socket transport;
        private final List<HandshakeCompletedListener> listeners = new ArrayList<>();
        private SSLParameters parameters;
        private SSLSocket tls;
        private boolean authenticated;

        /**
         * Create an unconnected TLS-only facade for JNDI's connect-timeout path.
         *
         * @param policy Required record policy.
         */
        ConnectingSocket(LdapsConnectionPolicy policy)
        {
            this(policy, new Socket());
        }

        /**
         * Use the same TLS lifecycle for an existing transport and a newly connected one.
         *
         * @param policy Required record policy.
         * @param transport TCP transport to layer with TLS.
         */
        ConnectingSocket(LdapsConnectionPolicy policy, Socket transport)
        {
            this.policy = policy;
            this.transport = transport;
            parameters = policy.parameters();
        }

        /**
         * Require a connected TLS delegate; session and stream access authenticate it separately.
         *
         * @return The connected TLS delegate.
         */
        private SSLSocket connected()
        {
            if (tls == null) throw new IllegalStateException("LDAPS TLS socket is not connected");
            return tls;
        }

        /** @return The active transport for socket addresses and options. */
        private Socket socket() { return tls == null ? transport : tls; }

        /**
         * Connect and configure TLS before JNDI registers its handshake listeners.
         *
         * @param address Resolved or unresolved backend address.
         * @param timeout TCP connection timeout in milliseconds.
         * @throws IOException If connect or TLS setup fails.
         */
        @Override public void connect(SocketAddress address, int timeout) throws IOException
        {
            try {
                transport.connect(address, timeout);
                tls = layer(policy, transport, transport.getPort(), true, parameters);
                for (HandshakeCompletedListener listener : listeners) tls.addHandshakeCompletedListener(listener);
            } catch (IOException | RuntimeException e) {
                try { transport.close(); } catch (IOException ignored) { }
                throw LdapsFailure.classify(e);
            }
        }

        /**
         * Connect using the bounded default connection timeout.
         *
         * @param address Backend address.
         * @throws IOException If connect or TLS setup fails.
         */
        @Override public void connect(SocketAddress address) throws IOException { connect(address, TIMEOUT); }

        /**
         * Retain listeners registered before connection.
         *
         * @param listener Listener for TLS handshake completion.
         */
        @Override public void addHandshakeCompletedListener(HandshakeCompletedListener listener)
        {
            if (tls == null) listeners.add(listener);
            else tls.addHandshakeCompletedListener(listener);
        }

        /**
         * Remove a previously registered listener.
         *
         * @param listener Registered listener.
         */
        @Override public void removeHandshakeCompletedListener(HandshakeCompletedListener listener)
        {
            if (tls == null) listeners.remove(listener);
            else tls.removeHandshakeCompletedListener(listener);
        }

        /**
         * Keep this factory client-only.
         *
         * @param client Must be true.
         */
        @Override public void setUseClientMode(boolean client) { if (!client) throw new IllegalArgumentException("LDAPS client mode required"); }

        /** @return Always true for this client-only factory. */
        @Override public boolean getUseClientMode() { return true; }

        /**
         * Return only the authenticated TLS input stream.
         *
         * @return The current socket value.
         * @throws java.io.IOException If the socket operation fails.
         */
        @Override public java.io.InputStream getInputStream() throws java.io.IOException
        {
            startHandshake();
            return connected().getInputStream();
        }

        /**
         * Return only the authenticated TLS output stream.
         *
         * @return The current socket value.
         * @throws java.io.IOException If the socket operation fails.
         */
        @Override public java.io.OutputStream getOutputStream() throws java.io.IOException
        {
            startHandshake();
            return connected().getOutputStream();
        }

        /**
         * Complete the first native handshake after callers can register their listeners.
         * Subsequent requests recheck the session without TLS 1.2 renegotiation.
         *
         * @throws java.io.IOException If the socket operation fails.
         */
        @Override public synchronized void startHandshake() throws java.io.IOException
        {
            SSLSocket socket = connected();
            try {
                int previousTimeout = socket.getSoTimeout();
                if (!authenticated) {
                    SSLParameters required = socket.getSSLParameters();
                    required.setEndpointIdentificationAlgorithm("LDAPS");
                    required.setServerNames(policy.parameters().getServerNames());
                    socket.setSSLParameters(required);
                    socket.setSoTimeout(previousTimeout == 0 ? TIMEOUT : previousTimeout);
                    socket.startHandshake();
                }
                policy.validateSession(socket.getSession());
                if (!authenticated) socket.setSoTimeout(previousTimeout);
                authenticated = true;
            } catch (java.security.cert.CertificateException | IOException | RuntimeException e) {
                try { socket.close(); } catch (IOException ignored) { }
                try { transport.close(); } catch (IOException ignored) { }
                throw LdapsFailure.classify(e);
            }
        }

        /**
         * Return the validated TLS session.
         * Validation failure is reported as an IllegalStateException with a bounded cause.
         *
         * @return The current socket value.
         */
        @Override public SSLSession getSession()
        {
            try {
                startHandshake();
                return connected().getSession();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * Return the active TLS handshake session.
         *
         * @return The current socket value.
         */
        @Override public SSLSession getHandshakeSession() { return tls == null ? null : tls.getHandshakeSession(); }

        /**
         * Return supported policy-context cipher suites.
         *
         * @return The current socket value.
         */
        @Override public String[] getSupportedCipherSuites() { return policy.sockets().getSupportedCipherSuites(); }

        /**
         * Return enabled cipher suites.
         *
         * @return The current socket value.
         */
        @Override public String[] getEnabledCipherSuites() { return tls == null ? parameters.getCipherSuites() : tls.getEnabledCipherSuites(); }

        /**
         * Return policy-context protocols.
         *
         * @return The current socket value.
         */
        @Override public String[] getSupportedProtocols() { return policy.supportedProtocols(); }

        /**
         * Return enabled protocols.
         *
         * @return The current socket value.
         */
        @Override public String[] getEnabledProtocols() { return tls == null ? parameters.getProtocols() : tls.getEnabledProtocols(); }

        /**
         * Return current TLS parameters.
         *
         * @return The current socket value.
         */
        @Override public SSLParameters getSSLParameters() { return tls == null ? parameters : tls.getSSLParameters(); }

        /**
         * Return required client authentication state.
         *
         * @return The current socket value.
         */
        @Override public boolean getNeedClientAuth() { return tls == null ? parameters.getNeedClientAuth() : tls.getNeedClientAuth(); }

        /**
         * Return optional client authentication state.
         *
         * @return The current socket value.
         */
        @Override public boolean getWantClientAuth() { return tls == null ? parameters.getWantClientAuth() : tls.getWantClientAuth(); }

        /**
         * Return TLS session creation state.
         *
         * @return The current socket value.
         */
        @Override public boolean getEnableSessionCreation() { return tls == null || tls.getEnableSessionCreation(); }

        /**
         * Bind the TCP transport before TLS connection.
         *
         * @param address Socket option or address value.
         * @throws IOException If the socket operation fails.
         */
        @Override public void bind(SocketAddress address) throws IOException { socket().bind(address); }

        /**
         * Close the owned TLS and TCP transport.
         *
         * @throws IOException If the socket operation fails.
         */
        @Override public void close() throws IOException { socket().close(); }

        /**
         * Return the connected backend address.
         *
         * @return The current socket value.
         */
        @Override public InetAddress getInetAddress() { return socket().getInetAddress(); }

        /**
         * Return the local transport address.
         *
         * @return The current socket value.
         */
        @Override public InetAddress getLocalAddress() { return socket().getLocalAddress(); }

        /**
         * Return the remote transport port.
         *
         * @return The current socket value.
         */
        @Override public int getPort() { return socket().getPort(); }

        /**
         * Return the local transport port.
         *
         * @return The current socket value.
         */
        @Override public int getLocalPort() { return socket().getLocalPort(); }

        /**
         * Return the remote transport binding.
         *
         * @return The current socket value.
         */
        @Override public SocketAddress getRemoteSocketAddress() { return socket().getRemoteSocketAddress(); }

        /**
         * Return the local transport binding.
         *
         * @return The current socket value.
         */
        @Override public SocketAddress getLocalSocketAddress() { return socket().getLocalSocketAddress(); }

        /**
         * Return the transport channel, if any.
         *
         * @return The current socket value.
         */
        @Override public java.nio.channels.SocketChannel getChannel() { return socket().getChannel(); }

        /**
         * Return transport connection state.
         *
         * @return The current socket value.
         */
        @Override public boolean isConnected() { return socket().isConnected(); }

        /**
         * Return local binding state.
         *
         * @return The current socket value.
         */
        @Override public boolean isBound() { return socket().isBound(); }

        /**
         * Return transport closure state.
         *
         * @return The current socket value.
         */
        @Override public boolean isClosed() { return socket().isClosed(); }

        /**
         * Return TLS input shutdown state.
         *
         * @return The current socket value.
         */
        @Override public boolean isInputShutdown() { return socket().isInputShutdown(); }

        /**
         * Return TLS output shutdown state.
         *
         * @return The current socket value.
         */
        @Override public boolean isOutputShutdown() { return socket().isOutputShutdown(); }

        /**
         * Shut down TLS input.
         *
         * @throws IOException If the socket operation fails.
         */
        @Override public void shutdownInput() throws IOException { connected().shutdownInput(); }

        /**
         * Shut down TLS output.
         *
         * @throws IOException If the socket operation fails.
         */
        @Override public void shutdownOutput() throws IOException { connected().shutdownOutput(); }

        /**
         * Set the TCP no-delay option.
         *
         * @param value Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setTcpNoDelay(boolean value) throws SocketException { socket().setTcpNoDelay(value); }

        /**
         * Return the TCP no-delay option.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public boolean getTcpNoDelay() throws SocketException { return socket().getTcpNoDelay(); }

        /**
         * Set transport linger behavior.
         *
         * @param enabled Socket option or address value.
         * @param seconds Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setSoLinger(boolean enabled, int seconds) throws SocketException { socket().setSoLinger(enabled, seconds); }

        /**
         * Return transport linger duration.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public int getSoLinger() throws SocketException { return socket().getSoLinger(); }

        /**
         * Set the transport out-of-band option.
         *
         * @param value Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setOOBInline(boolean value) throws SocketException { socket().setOOBInline(value); }

        /**
         * Return the transport out-of-band option.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public boolean getOOBInline() throws SocketException { return socket().getOOBInline(); }

        /**
         * Set the read and handshake timeout.
         *
         * @param milliseconds Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setSoTimeout(int milliseconds) throws SocketException { socket().setSoTimeout(milliseconds); }

        /**
         * Return the read timeout.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public int getSoTimeout() throws SocketException { return socket().getSoTimeout(); }

        /**
         * Set the send buffer size.
         *
         * @param bytes Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setSendBufferSize(int bytes) throws SocketException { socket().setSendBufferSize(bytes); }

        /**
         * Return the send buffer size.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public int getSendBufferSize() throws SocketException { return socket().getSendBufferSize(); }

        /**
         * Set the receive buffer size.
         *
         * @param bytes Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setReceiveBufferSize(int bytes) throws SocketException { socket().setReceiveBufferSize(bytes); }

        /**
         * Return the receive buffer size.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public int getReceiveBufferSize() throws SocketException { return socket().getReceiveBufferSize(); }

        /**
         * Set TCP keepalive.
         *
         * @param value Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setKeepAlive(boolean value) throws SocketException { socket().setKeepAlive(value); }

        /**
         * Return TCP keepalive state.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public boolean getKeepAlive() throws SocketException { return socket().getKeepAlive(); }

        /**
         * Set the transport traffic class.
         *
         * @param value Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setTrafficClass(int value) throws SocketException { socket().setTrafficClass(value); }

        /**
         * Return the transport traffic class.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public int getTrafficClass() throws SocketException { return socket().getTrafficClass(); }

        /**
         * Set transport address reuse.
         *
         * @param value Socket option or address value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public void setReuseAddress(boolean value) throws SocketException { socket().setReuseAddress(value); }

        /**
         * Return transport address reuse.
         *
         * @return The current socket value.
         * @throws SocketException If the socket operation fails.
         */
        @Override public boolean getReuseAddress() throws SocketException { return socket().getReuseAddress(); }

        /**
         * Delegate urgent-data rejection to the TLS socket.
         *
         * @param value Socket option or address value.
         * @throws IOException If the socket operation fails.
         */
        @Override public void sendUrgentData(int value) throws IOException { connected().sendUrgentData(value); }

        /**
         * Set TLS options before or after connection.
         *
         * @param suites Requested TLS option.
         */
        @Override public void setEnabledCipherSuites(String[] suites)
        {
            parameters.setCipherSuites(suites);
            if (tls != null) tls.setEnabledCipherSuites(suites);
        }

        /**
         * Set TLS options before or after connection.
         *
         * @param protocols Requested TLS option.
         */
        @Override public void setEnabledProtocols(String[] protocols)
        {
            parameters.setProtocols(protocols);
            if (tls != null) tls.setEnabledProtocols(protocols);
        }

        /**
         * Set TLS options before or after connection.
         *
         * @param value Requested TLS option.
         */
        @Override public void setSSLParameters(SSLParameters value)
        {
            parameters = value;
            if (tls != null) tls.setSSLParameters(value);
        }

        /**
         * Set TLS options before or after connection.
         *
         * @param value Requested TLS option.
         */
        @Override public void setNeedClientAuth(boolean value)
        {
            parameters.setNeedClientAuth(value);
            if (tls != null) tls.setNeedClientAuth(value);
        }

        /**
         * Set TLS options before or after connection.
         *
         * @param value Requested TLS option.
         */
        @Override public void setWantClientAuth(boolean value)
        {
            parameters.setWantClientAuth(value);
            if (tls != null) tls.setWantClientAuth(value);
        }

        /**
         * Set session creation behavior; new connections require session creation.
         *
         * @param enabled Whether sessions may be created.
         */
        @Override public void setEnableSessionCreation(boolean enabled)
        {
            if (tls != null) tls.setEnableSessionCreation(enabled);
            else if (!enabled) throw new IllegalArgumentException("LDAPS requires a TLS session");
        }
    }
}
