/**
 * Bounded Directory Connector LDAPS diagnostics.
 */
package com.untangle.app.directory_connector;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import javax.naming.AuthenticationException;
import javax.naming.NamingException;
import javax.naming.ServiceUnavailableException;
import javax.net.ssl.SSLException;

/** An internal failure whose public message never contains peer or credential input. */
final class LdapsFailure extends IOException
{
    private static final long serialVersionUID = 1L;

    /** Stable categories shared by context creation and Directory Test. */
    enum Code { TRUST, IDENTITY, CERTIFICATE, TRUST_INPUT, TLS, TIMEOUT, BIND, POLICY_UNAVAILABLE }

    private final Code code;

    /**
     * Create a bounded failure without retaining an unsafe exception message.
     *
     * @param code Fixed failure category.
     */
    LdapsFailure(Code code)
    {
        super("LDAPS_" + code.name() + ": " + message(code));
        this.code = code;
    }

    /** @return The stable failure category. */
    Code code() { return code; }

    /**
     * Describe a category using only constant, administrator-actionable text.
     *
     * @param code Fixed failure category.
     * @return Safe diagnostic text.
     */
    private static String message(Code code)
    {
        switch (code) {
        case TRUST: return "Server certificate is not trusted; check the selected roots and server chain.";
        case IDENTITY: return "Server certificate does not match the configured LDAP host.";
        case CERTIFICATE: return "Server certificate is invalid, expired, not yet valid, or unsuitable for TLS server authentication.";
        case TRUST_INPUT: return "LDAPS trust settings are invalid; check the enrolled certificates.";
        case TLS: return "TLS connection failed; check server availability, protocol and algorithm compatibility.";
        case TIMEOUT: return "Directory connection or TLS handshake timed out.";
        case BIND: return "Directory rejected the supplied bind credentials.";
        default: return "The configured LDAPS policy or selected public-root catalog is unavailable.";
        }
    }

    /**
     * Classify nested JNDI/JSSE failures without returning their untrusted messages.
     *
     * @param failure Failure from policy setup, TLS or LDAP bind.
     * @return A bounded diagnostic.
     */
    static LdapsFailure classify(Throwable failure)
    {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Code result = Code.TLS;
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof LdapsFailure) return (LdapsFailure) cause;
            if (cause instanceof SocketTimeoutException) return new LdapsFailure(Code.TIMEOUT);
            if (cause instanceof javax.naming.TimeLimitExceededException ||
                (cause instanceof NamingException && String.valueOf(cause.getMessage()).startsWith("LDAP response read timed out"))) {
                return new LdapsFailure(Code.TIMEOUT);
            }
            if (cause instanceof AuthenticationException) return new LdapsFailure(Code.BIND);
            if (cause instanceof CertificateExpiredException || cause instanceof CertificateNotYetValidException) {
                return new LdapsFailure(Code.CERTIFICATE);
            }
            if (cause instanceof CertPathValidatorException) {
                CertPathValidatorException.Reason reason = ((CertPathValidatorException) cause).getReason();
                if (reason != java.security.cert.PKIXReason.NO_TRUST_ANCHOR &&
                    reason != java.security.cert.PKIXReason.NAME_CHAINING &&
                    reason != CertPathValidatorException.BasicReason.UNSPECIFIED) return new LdapsFailure(Code.CERTIFICATE);
                result = Code.TRUST;
            } else if (cause instanceof CertificateException) {
                // Native JSSE endpoint identification has no dedicated exception subtype.
                String text = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT);
                if (text.contains("no name matching") || text.contains("no subject alternative") ||
                    text.contains("doesn't match") || text.contains("does not match")) {
                    return new LdapsFailure(Code.IDENTITY);
                }
                if (text.contains("pkix") || text.contains("certification path")) result = Code.TRUST;
                else result = Code.CERTIFICATE;
            } else if (cause instanceof SSLException) {
                result = Code.TLS;
            }
        }
        return new LdapsFailure(result);
    }

    /**
     * Convert to the existing JNDI contract without exporting the original exception graph.
     *
     * @return Authentication failure for a rejected bind; unavailable otherwise.
     */
    NamingException namingException()
    {
        NamingException exception = code == Code.BIND ? new AuthenticationException(getMessage()) : new ServiceUnavailableException(getMessage());
        exception.setRootCause(this);
        return exception;
    }
}
