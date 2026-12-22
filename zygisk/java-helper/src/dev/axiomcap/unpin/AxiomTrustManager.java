package dev.axiomcap.unpin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Socket;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Strict ca_bound / session-MAC TrustManager wrapper supporting both X509TrustManager,
 * X509ExtendedTrustManager, and Android's X509TrustManagerExtensions reflection signature.
 */
public class AxiomTrustManager implements X509TrustManager {
  private final X509TrustManager delegate;

  public AxiomTrustManager(X509TrustManager delegate) {
    this.delegate = delegate;
  }

  public static TrustManager wrap(TrustManager tm) {
    if (tm == null || tm instanceof AxiomTrustManager || tm instanceof Extended) {
      return tm;
    }
    if (tm instanceof X509ExtendedTrustManager) {
      return new Extended((X509ExtendedTrustManager) tm);
    }
    if (tm instanceof X509TrustManager) {
      return new AxiomTrustManager((X509TrustManager) tm);
    }
    return tm;
  }

  public static TrustManager[] wrapArray(TrustManager[] tms) {
    if (tms == null || tms.length == 0) {
      return tms;
    }
    TrustManager[] out = new TrustManager[tms.length];
    for (int i = 0; i < tms.length; i++) {
      out[i] = wrap(tms[i]);
    }
    return out;
  }

  static boolean isAxiomVerified(X509Certificate[] chain, String host) {
    if (chain == null || chain.length == 0 || chain[0] == null) {
      return false;
    }
    try {
      byte[] der = chain[0].getEncoded();
      if (der == null || der.length == 0) {
        return false;
      }
      int rc = NativeBridge.nativeEvaluateLeaf(der, host != null ? host : "");
      if (rc == 1) {
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_PROVIDER_SSL_CONTEXT);
        return true;
      }
    } catch (CertificateEncodingException ignored) {
      // Fall through to original delegate.
    }
    return false;
  }

  static String extractHost(Socket socket) {
    if (socket instanceof SSLSocket) {
      try {
        String h = ((SSLSocket) socket).getHandshakeSession().getPeerHost();
        if (h != null && !h.isEmpty()) return h;
      } catch (Throwable ignored) {
      }
    }
    if (socket != null && socket.getInetAddress() != null) {
      return socket.getInetAddress().getHostName();
    }
    return "";
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String authType)
      throws CertificateException {
    if (delegate != null) delegate.checkClientTrusted(chain, authType);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String authType)
      throws CertificateException {
    if (isAxiomVerified(chain, "")) return;
    if (delegate != null) delegate.checkServerTrusted(chain, authType);
  }

  @Override
  public X509Certificate[] getAcceptedIssuers() {
    return delegate != null ? delegate.getAcceptedIssuers() : new X509Certificate[0];
  }

  /** Extended variant preserving X509ExtendedTrustManager and X509TrustManagerExtensions API. */
  public static final class Extended extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager delegate;
    private final Method hostCheckMethod;
    private final Method sameTrustConfigMethod;

    public Extended(X509ExtendedTrustManager delegate) {
      this.delegate = delegate;
      Method m = null;
      Method same = null;
      if (delegate != null) {
        try {
          m = delegate
              .getClass()
              .getMethod(
                  "checkServerTrusted", X509Certificate[].class, String.class, String.class);
        } catch (NoSuchMethodException ignored) {
        }
        try {
          same = delegate
              .getClass()
              .getMethod("isSameTrustConfiguration", String.class, String.class);
        } catch (NoSuchMethodException ignored) {
        }
      }
      this.hostCheckMethod = m;
      this.sameTrustConfigMethod = same;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      if (delegate != null) delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      if (delegate != null) delegate.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      if (delegate != null) delegate.checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      if (isAxiomVerified(chain, "")) return;
      if (delegate != null) delegate.checkServerTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      if (isAxiomVerified(chain, extractHost(socket))) return;
      if (delegate != null) delegate.checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      String host = (engine != null && engine.getPeerHost() != null) ? engine.getPeerHost() : "";
      if (isAxiomVerified(chain, host)) return;
      if (delegate != null) delegate.checkServerTrusted(chain, authType, engine);
    }

    /** Required by android.net.http.X509TrustManagerExtensions (Cronet / WebView). */
    @SuppressWarnings("unchecked")
    public List<X509Certificate> checkServerTrusted(
        X509Certificate[] chain, String authType, String host) throws CertificateException {
      if (isAxiomVerified(chain, host)) {
        return Arrays.asList(chain);
      }
      if (delegate != null && hostCheckMethod != null) {
        try {
          Object res = hostCheckMethod.invoke(delegate, chain, authType, host);
          if (res instanceof List) {
            return (List<X509Certificate>) res;
          }
        } catch (InvocationTargetException e) {
          Throwable cause = e.getCause();
          if (cause instanceof CertificateException) throw (CertificateException) cause;
          if (cause instanceof RuntimeException) throw (RuntimeException) cause;
          throw new CertificateException(cause);
        } catch (IllegalAccessException e) {
          throw new CertificateException(e);
        }
      }
      if (delegate != null) {
        delegate.checkServerTrusted(chain, authType);
      }
      return Arrays.asList(chain);
    }

    /** Optional method queried by android.net.http.X509TrustManagerExtensions. */
    public boolean isSameTrustConfiguration(String hostname1, String hostname2) {
      if (delegate != null && sameTrustConfigMethod != null) {
        try {
          Object res = sameTrustConfigMethod.invoke(delegate, hostname1, hostname2);
          if (res instanceof Boolean) {
            return (Boolean) res;
          }
        } catch (Throwable ignored) {
        }
      }
      return true;
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return delegate != null ? delegate.getAcceptedIssuers() : new X509Certificate[0];
    }
  }
}
