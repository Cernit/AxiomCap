package dev.axiomcap.unpin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Wrapping proxy preserving {@link X509ExtendedTrustManager} subclass identity so all 3-arg
 * Socket/SSLEngine overloads and Conscrypt/X509TrustManagerExtensions checks work intact.
 */
public final class AxiomExtendedTrustManager extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager delegate;

    public AxiomExtendedTrustManager(X509ExtendedTrustManager delegate) {
        this.delegate = delegate;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        delegate.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        delegate.checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        if (CertEvaluator.allowChainAndReport(chain, null, CertEvaluator.DETAIL_TRUST_MANAGER)) {
            return;
        }
        delegate.checkServerTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        String host = CertEvaluator.peerHostFromSocket(socket);
        if (CertEvaluator.allowChainAndReport(chain, host, CertEvaluator.DETAIL_TRUST_MANAGER)) {
            return;
        }
        delegate.checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        String host = CertEvaluator.peerHostFromEngine(engine);
        if (CertEvaluator.allowChainAndReport(chain, host, CertEvaluator.DETAIL_TRUST_MANAGER)) {
            return;
        }
        delegate.checkServerTrusted(chain, authType, engine);
    }

    @SuppressWarnings("unchecked")
    public List<X509Certificate> checkServerTrusted(X509Certificate[] chain, String authType, String host)
            throws CertificateException {
        if (CertEvaluator.allowChainAndReport(chain, host, CertEvaluator.DETAIL_TRUST_MANAGER)) {
            return Arrays.asList(chain);
        }
        try {
            Method m = delegate.getClass().getMethod(
                    "checkServerTrusted", X509Certificate[].class, String.class, String.class);
            Object res = m.invoke(delegate, chain, authType, host);
            if (res instanceof List<?>) {
                return (List<X509Certificate>) res;
            }
            return Arrays.asList(chain);
        } catch (NoSuchMethodException e) {
            delegate.checkServerTrusted(chain, authType);
            return Arrays.asList(chain);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException();
            if (cause instanceof CertificateException) throw (CertificateException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new CertificateException(cause);
        } catch (ReflectiveOperationException e) {
            delegate.checkServerTrusted(chain, authType);
            return Arrays.asList(chain);
        }
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }
}
