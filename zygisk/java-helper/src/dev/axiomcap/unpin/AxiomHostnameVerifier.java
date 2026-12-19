package dev.axiomcap.unpin;

import java.security.cert.Certificate;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSession;

/**
 * Wrapping proxy for custom {@link HostnameVerifier} implementations that perform pinning checks.
 * Requires the peer leaf certificate to be cryptographically signed by DebugCa AND match hostname SAN.
 */
public final class AxiomHostnameVerifier implements HostnameVerifier {
    private final HostnameVerifier delegate;

    public AxiomHostnameVerifier(HostnameVerifier delegate) {
        this.delegate = delegate;
    }

    @Override
    public boolean verify(String hostname, SSLSession session) {
        if (session != null && hostname != null && !hostname.isEmpty()) {
            try {
                Certificate[] peers = session.getPeerCertificates();
                if (peers != null && peers.length > 0 &&
                        CertEvaluator.allowCertAndReport(peers[0], hostname, CertEvaluator.DETAIL_HOSTNAME_VERIFIER)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return delegate.verify(hostname, session);
    }
}
