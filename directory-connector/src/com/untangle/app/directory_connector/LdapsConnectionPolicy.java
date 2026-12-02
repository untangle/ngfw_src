/**
 * Immutable, record-specific Directory Connector LDAPS trust policy.
 */
package com.untangle.app.directory_connector;

import java.net.IDN;
import java.net.Socket;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/** A settings-generation snapshot; never consults global Java or locally added OS roots. */
final class LdapsConnectionPolicy
{
    private final String host;
    private final int port;
    private final SSLContext context;

    /**
     * Build an independent PKIX context from only this record's selected trust sources.
     *
     * @param server Server settings for this adapter generation.
     * @param catalog Application's immutable public-root generation; may be unavailable for uploaded-only records.
     * @throws LdapsFailure If identity, trust inputs, selected catalog or TLS setup is unavailable.
     */
    LdapsConnectionPolicy(ActiveDirectoryServer server, LdapsPublicRootCatalog catalog) throws LdapsFailure
    {
        String configured = server.getLDAPHost();
        if (configured == null || configured.isEmpty() || !configured.equals(configured.trim()) ||
            configured.matches(".*[\\s/@?#\\\\].*") || server.getLDAPPort() < 1 || server.getLDAPPort() > 65535) {
            throw new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE);
        }
        host = configured.startsWith("[") && configured.endsWith("]") ? configured.substring(1, configured.length() - 1) : configured;
        port = server.getLDAPPort();
        List<X509Certificate> authorities = new ArrayList<>();
        List<X509Certificate> exactServers = new ArrayList<>();
        if (server.getIncludePublicRoots()) {
            if (catalog == null) throw new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE);
            try {
                catalog.requireAvailableFor(server);
                authorities.addAll(catalog.certificates());
            } catch (IllegalStateException e) {
                throw new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE);
            }
        }
        try {
            List<LdapsTrustAnchor> anchors = server.getLdapsTrustAnchors();
            if (anchors.size() > LdapsTrustAnchor.MAX_ANCHORS) throw new IllegalArgumentException();
            int bytes = 0;
            for (LdapsTrustAnchor input : anchors) {
                LdapsTrustAnchor anchor = input.canonicalize();
                X509Certificate certificate = anchor.certificate();
                bytes += certificate.getEncoded().length;
                if (bytes > LdapsTrustAnchor.MAX_RECORD_DER_BYTES) throw new IllegalArgumentException();
                if ("CA".equals(anchor.getKind())) authorities.add(certificate);
                else exactServers.add(certificate);
            }
            if (authorities.isEmpty() && exactServers.isEmpty()) throw new IllegalArgumentException();
        } catch (Exception e) {
            throw new LdapsFailure(LdapsFailure.Code.TRUST_INPUT);
        }
        try {
            context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new ServerTrustManager(authorities, exactServers)}, null);
            parameters(); // Reject an unusable DNS/SNI identity before opening any connection.
        } catch (Exception e) {
            throw new LdapsFailure(LdapsFailure.Code.POLICY_UNAVAILABLE);
        }
    }

    /** @return The configured TLS reference identity, never a resolved backend name. */
    String host() { return host; }
    /** @return The configured directory port. */
    int port() { return port; }
    /** @return The record-scoped JSSE socket factory. */
    SSLSocketFactory sockets() { return context.getSocketFactory(); }
    /** @return The record context's supported protocols, including protocols disabled by default. */
    String[] supportedProtocols() { return context.getSupportedSSLParameters().getProtocols(); }

    /**
     * Recheck current validity even when JSSE resumes a previously authenticated TLS session.
     *
     * @param session Authenticated TLS session.
     * @throws CertificateException If the session's certificate is no longer valid or suitable.
     * @throws javax.net.ssl.SSLPeerUnverifiedException If the peer is unauthenticated.
     */
    void validateSession(javax.net.ssl.SSLSession session) throws CertificateException, javax.net.ssl.SSLPeerUnverifiedException
    {
        java.security.cert.Certificate[] peer = session.getPeerCertificates();
        X509Certificate[] chain = new X509Certificate[peer.length];
        for (int i = 0; i < peer.length; i++) chain[i] = (X509Certificate) peer[i];
        ServerTrustManager.validatePeer(chain);
    }

    /**
     * Explicitly enable native LDAP identity checks, even if JNDI's global switch is disabled.
     * IP literals use IP SAN matching and send no DNS SNI.
     *
     * @return Independent parameters for a new client socket.
     */
    SSLParameters parameters()
    {
        SSLParameters parameters = context.getDefaultSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("LDAPS");
        if (host.indexOf(':') < 0 && !host.matches("[0-9.]+")) {
            String dns = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
            parameters.setServerNames(Collections.singletonList(new SNIHostName(IDN.toASCII(dns))));
        } else {
            parameters.setServerNames(Collections.emptyList());
        }
        return parameters;
    }

    /**
     * Build a PKIX trust manager without implicitly selecting the JVM default store.
     *
     * @param certificates Explicit CA or exact-server trust entries.
     * @return An extended PKIX trust manager, or null when that trust set is empty.
     * @throws Exception If trust-store initialization fails.
     */
    private static X509ExtendedTrustManager manager(List<X509Certificate> certificates) throws Exception
    {
        if (certificates.isEmpty()) return null;
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int index = 0;
        for (X509Certificate certificate : certificates) store.setCertificateEntry("anchor-" + index++, certificate);
        TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
        factory.init(store);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509ExtendedTrustManager) return (X509ExtendedTrustManager) manager;
        }
        throw new IllegalStateException("Extended PKIX trust manager unavailable");
    }

    /** Retain native JSSE identity/algorithm checks and constrain exact self-signed authorization. */
    private static final class ServerTrustManager extends X509ExtendedTrustManager
    {
        private final X509ExtendedTrustManager authorities;
        private final X509ExtendedTrustManager exact;
        private final List<X509Certificate> exactServers;

        /**
         * Keep CA authority separate from exact enrolled server certificates.
         *
         * @param authorities Selected CA trust anchors.
         * @param exactServers Exact self-signed server enrollments.
         * @throws Exception If a trust manager cannot be initialized.
         */
        ServerTrustManager(List<X509Certificate> authorities, List<X509Certificate> exactServers) throws Exception
        {
            this.authorities = manager(authorities);
            this.exact = manager(exactServers);
            this.exactServers = Collections.unmodifiableList(new ArrayList<>(exactServers));
        }

        /**
         * Enforce peer validity and suitability, then select its permitted trust set.
         *
         * @param chain Presented server chain.
         * @return CA trust manager or the exact-leaf manager for a byte-identical enrollment.
         * @throws CertificateException If the peer is invalid or has no authorized trust set.
         */
        private X509ExtendedTrustManager select(X509Certificate[] chain) throws CertificateException
        {
            validatePeer(chain);
            for (X509Certificate enrolled : exactServers) {
                if (MessageDigest.isEqual(chain[0].getEncoded(), enrolled.getEncoded())) return exact;
            }
            if (authorities == null) throw new CertificateException("No authorized certification path");
            return authorities;
        }

        /**
         * Enforce certificate lifetime and TLS server suitability independently of PKIX anchor rules.
         *
         * @param chain Presented or resumed peer chain.
         * @throws CertificateException If any certificate is invalid or the leaf is unsuitable.
         */
        private static void validatePeer(X509Certificate[] chain) throws CertificateException
        {
            if (chain == null || chain.length == 0) throw new CertificateException("Missing server certificate");
            for (X509Certificate certificate : chain) certificate.checkValidity();
            X509Certificate leaf = chain[0];
            List<String> eku = leaf.getExtendedKeyUsage();
            boolean[] usage = leaf.getKeyUsage();
            if (leaf.getBasicConstraints() >= 0 || leaf.hasUnsupportedCriticalExtension() ||
                (eku != null && !eku.contains("1.3.6.1.5.5.7.3.1") && !eku.contains("2.5.29.37.0")) ||
                (usage != null && !usage[0] && (usage.length <= 2 || !usage[2]))) {
                throw new CertificateException("Unsuitable TLS server certificate");
            }
        }

        /**
         * Validate with native JSSE LDAPS endpoint identification on the identity-bound socket.
         *
         * @param chain Presented chain.
         * @param authType JSSE authentication type.
         * @param socket Handshaking TLS socket.
         * @throws CertificateException If validation fails.
         */
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException
        {
            select(chain).checkServerTrusted(chain, authType, socket);
        }

        /**
         * Validate an engine using the same record-specific constraints.
         *
         * @param chain Presented chain.
         * @param authType JSSE authentication type.
         * @param engine Handshaking TLS engine.
         * @throws CertificateException If validation fails.
         */
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException
        {
            select(chain).checkServerTrusted(chain, authType, engine);
        }

        /**
         * Refuse validation without a TLS identity context.
         *
         * @param chain Presented chain.
         * @param authType Authentication type.
         * @throws CertificateException Always, because endpoint identity is unavailable.
         */
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException
        {
            throw new CertificateException("TLS identity context required");
        }

        /** @return No client-authentication issuer advertisements. */
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }

        /**
         * Client authentication is outside this server-only policy.
         *
         * @param chain Client chain.
         * @param authType Authentication type.
         * @throws CertificateException Always.
         */
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException
        {
            throw new CertificateException("Client trust unavailable");
        }

        /**
         * Client authentication is outside this server-only policy.
         *
         * @param chain Client chain.
         * @param authType Authentication type.
         * @param socket Client socket.
         * @throws CertificateException Always.
         */
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException
        {
            checkClientTrusted(chain, authType);
        }

        /**
         * Client authentication is outside this server-only policy.
         *
         * @param chain Client chain.
         * @param authType Authentication type.
         * @param engine Client engine.
         * @throws CertificateException Always.
         */
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException
        {
            checkClientTrusted(chain, authType);
        }
    }
}
