package dev.axiomcap.unpin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.X509TrustManager;

/**
 * Wrapping proxy for custom {@link X509TrustManager} implementations passed to SSLContext.init.
 * Only bypasses when the leaf certificate is cryptographically verified as signed by the device's
 * AxiomCap DebugCa (or when permissive mode with an active capture lease is enabled).
 */
public final class AxiomTrustManager implements X509TrustManager {
    private final X509TrustManager delegate;

    public AxiomTrustManager(X509TrustManager delegate) {
        this.delegate = delegate;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        if (CertEvaluator.allowChainAndReport(chain, null, CertEvaluator.DETAIL_TRUST_MANAGER)) {
            return;
        }
        delegate.checkServerTrusted(chain, authType);
    }

    /**
     * Conscrypt / android.net.http.X509TrustManagerExtensions reflective 3-arg host overload.
     */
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
