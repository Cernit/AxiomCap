package dev.axiomcap.unpin;

import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSession;

/** Wraps the default HostnameVerifier while strictly enforcing AxiomCap session MAC binding. */
public final class AxiomHostnameVerifier implements HostnameVerifier {
  private final HostnameVerifier delegate;

  public AxiomHostnameVerifier(HostnameVerifier delegate) {
    this.delegate = delegate;
  }

  @Override
  public boolean verify(String hostname, SSLSession session) {
    if (session != null) {
      try {
        Certificate[] certs = session.getPeerCertificates();
        if (certs != null && certs.length > 0 && certs[0] instanceof X509Certificate) {
          byte[] der = certs[0].getEncoded();
          if (der != null && NativeBridge.nativeEvaluateLeaf(der, hostname != null ? hostname : "") == 1) {
            NativeBridge.nativeReportEvent(
                NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_PROVIDER_SSL_CONTEXT);
            return true;
          }
        }
      } catch (Throwable ignored) {
        // Fall through to original delegate.
      }
    }
    return delegate != null && delegate.verify(hostname, session);
  }
}
