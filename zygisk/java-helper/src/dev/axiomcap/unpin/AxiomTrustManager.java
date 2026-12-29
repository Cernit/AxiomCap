package dev.axiomcap.unpin;

import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * TrustManager wrapper that feeds the authenticated real upstream certificate chain into the
 * application's original delegate so custom TrustManagers, pin checks, and ChainCleaners run
 * authentically on the real upstream chain and respect rejections in ca_bound mode (anti-Canary Pin).
 */
public class AxiomTrustManager implements X509TrustManager {
  private static final int MAX_CHAIN_CACHE = 64;

  // Bounded 64-entry LRU cache of parsed upstream X509Certificate[] keyed by SHA-256 of the
  // authenticated DER chain bytes returned by nativeReplayChain (always verified natively first).
  private static final LinkedHashMap<String, X509Certificate[]> CHAIN_CACHE =
      new LinkedHashMap<String, X509Certificate[]>(MAX_CHAIN_CACHE, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, X509Certificate[]> eldest) {
          return size() > MAX_CHAIN_CACHE;
        }
      };

  // Per-thread active cert identity stack: prevents infinite recursion or false ca_mismatch when
  // nested wrappers see the same chain[0] or its replayed upstream[0], while still allowing
  // unrelated nested HTTPS requests (e.g., OCSP/CRL fetches) made by the delegate.
  private static final ThreadLocal<ArrayList<X509Certificate>> ACTIVE_CERTS =
      new ThreadLocal<ArrayList<X509Certificate>>() {
        @Override
        protected ArrayList<X509Certificate> initialValue() {
          return new ArrayList<X509Certificate>(4);
        }
      };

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

  static boolean isReenteringCert(X509Certificate cert) {
    if (cert == null) return false;
    ArrayList<X509Certificate> stack = ACTIVE_CERTS.get();
    for (int i = stack.size() - 1; i >= 0; i--) {
      if (stack.get(i) == cert) {
        return true;
      }
    }
    return false;
  }

  static int pushActiveCerts(X509Certificate origLeaf, X509Certificate upstreamLeaf) {
    ArrayList<X509Certificate> stack = ACTIVE_CERTS.get();
    int mark = stack.size();
    if (origLeaf != null) stack.add(origLeaf);
    if (upstreamLeaf != null && upstreamLeaf != origLeaf) stack.add(upstreamLeaf);
    return mark;
  }

  static void popActiveCerts(int mark) {
    ArrayList<X509Certificate> stack = ACTIVE_CERTS.get();
    while (stack.size() > mark) {
      stack.remove(stack.size() - 1);
    }
  }

  private static String hashChainDers(byte[][] ders) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      for (byte[] d : ders) {
        int len = d != null ? d.length : 0;
        md.update((byte) (len >>> 24));
        md.update((byte) (len >>> 16));
        md.update((byte) (len >>> 8));
        md.update((byte) len);
        if (d != null && d.length > 0) {
          md.update(d);
        }
      }
      byte[] digest = md.digest();
      char[] hex = new char[digest.length * 2];
      final char[] digits = "0123456789abcdef".toCharArray();
      for (int i = 0; i < digest.length; i++) {
        int v = digest[i] & 0xFF;
        hex[i * 2] = digits[v >>> 4];
        hex[i * 2 + 1] = digits[v & 0x0F];
      }
      return new String(hex);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static X509Certificate[] parseUpstreamChain(byte[][] ders) {
    if (ders == null || ders.length == 0) return null;
    String key = hashChainDers(ders);
    if (key != null) {
      synchronized (CHAIN_CACHE) {
        X509Certificate[] cached = CHAIN_CACHE.get(key);
        if (cached != null) {
          return cached.clone();
        }
      }
    }
    try {
      CertificateFactory cf = CertificateFactory.getInstance("X.509");
      X509Certificate[] parsed = new X509Certificate[ders.length];
      for (int i = 0; i < ders.length; i++) {
        if (ders[i] == null || ders[i].length == 0) return null;
        parsed[i] = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(ders[i]));
      }
      if (key != null) {
        synchronized (CHAIN_CACHE) {
          CHAIN_CACHE.put(key, parsed.clone());
        }
      }
      return parsed;
    } catch (Throwable ignored) {
      return null;
    }
  }

  static X509Certificate[] resolveUpstreamChain(X509Certificate[] chain, String host) {
    if (chain == null || chain.length == 0 || chain[0] == null) {
      return null;
    }
    try {
      byte[] der = chain[0].getEncoded();
      if (der == null || der.length == 0) {
        return null;
      }
      byte[][] rawChain = NativeBridge.nativeReplayChain(der, host != null ? host : "");
      if (rawChain == null || rawChain.length == 0) {
        return null;
      }
      return parseUpstreamChain(rawChain);
    } catch (CertificateEncodingException ignored) {
      return null;
    }
  }

  static boolean isVerifiedFallback(X509Certificate[] chain, String host) {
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
        SSLSession session = ((SSLSocket) socket).getHandshakeSession();
        if (session != null) {
          String h = session.getPeerHost();
          if (h != null && !h.isEmpty()) return h;
        }
      } catch (Throwable ignored) {
      }
    }
    // Never fall back to socket.getInetAddress().getHostName(): reverse DNS or IP literals
    // can block the handshake thread or mismatch the DNS SAN in nativeReplayChain. Native
    // verification accepts an empty expected_sni while still validating HMAC + leaf SAN.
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
    if (chain == null || chain.length == 0 || isReenteringCert(chain[0])) {
      if (delegate != null) delegate.checkServerTrusted(chain, authType);
      return;
    }
    X509Certificate[] upstream = resolveUpstreamChain(chain, "");
    if (upstream == null) {
      if (isVerifiedFallback(chain, "")) return;
      if (delegate != null) delegate.checkServerTrusted(chain, authType);
      return;
    }
    int mark = pushActiveCerts(chain[0], upstream[0]);
    try {
      if (delegate != null) {
        delegate.checkServerTrusted(upstream, authType);
      }
      NativeBridge.nativeReportEvent(
          NativeBridge.EVENT_REPLAY_DELEGATE_OK, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
      NativeBridge.nativeReportEvent(
          NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
    } catch (CertificateException e) {
      if (NativeBridge.nativeShouldFallbackOnDelegateReject()) {
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_REPLAY_DELEGATE_REJECTED,
            NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
        return;
      }
      throw e;
    } finally {
      popActiveCerts(mark);
    }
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
      if (chain == null || chain.length == 0 || isReenteringCert(chain[0])) {
        if (delegate != null) delegate.checkServerTrusted(chain, authType);
        return;
      }
      X509Certificate[] upstream = resolveUpstreamChain(chain, "");
      if (upstream == null) {
        if (isVerifiedFallback(chain, "")) return;
        if (delegate != null) delegate.checkServerTrusted(chain, authType);
        return;
      }
      int mark = pushActiveCerts(chain[0], upstream[0]);
      try {
        if (delegate != null) delegate.checkServerTrusted(upstream, authType);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_REPLAY_DELEGATE_OK, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
      } catch (CertificateException e) {
        if (NativeBridge.nativeShouldFallbackOnDelegateReject()) {
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_REPLAY_DELEGATE_REJECTED,
              NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          return;
        }
        throw e;
      } finally {
        popActiveCerts(mark);
      }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      if (chain == null || chain.length == 0 || isReenteringCert(chain[0])) {
        if (delegate != null) delegate.checkServerTrusted(chain, authType, socket);
        return;
      }
      String host = extractHost(socket);
      X509Certificate[] upstream = resolveUpstreamChain(chain, host);
      if (upstream == null) {
        if (isVerifiedFallback(chain, host)) return;
        if (delegate != null) delegate.checkServerTrusted(chain, authType, socket);
        return;
      }
      int mark = pushActiveCerts(chain[0], upstream[0]);
      try {
        if (delegate != null) delegate.checkServerTrusted(upstream, authType, socket);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_REPLAY_DELEGATE_OK, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
      } catch (CertificateException e) {
        if (NativeBridge.nativeShouldFallbackOnDelegateReject()) {
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_REPLAY_DELEGATE_REJECTED,
              NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          return;
        }
        throw e;
      } finally {
        popActiveCerts(mark);
      }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      if (chain == null || chain.length == 0 || isReenteringCert(chain[0])) {
        if (delegate != null) delegate.checkServerTrusted(chain, authType, engine);
        return;
      }
      String host = (engine != null && engine.getPeerHost() != null) ? engine.getPeerHost() : "";
      X509Certificate[] upstream = resolveUpstreamChain(chain, host);
      if (upstream == null) {
        if (isVerifiedFallback(chain, host)) return;
        if (delegate != null) delegate.checkServerTrusted(chain, authType, engine);
        return;
      }
      int mark = pushActiveCerts(chain[0], upstream[0]);
      try {
        if (delegate != null) delegate.checkServerTrusted(upstream, authType, engine);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_REPLAY_DELEGATE_OK, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
      } catch (CertificateException e) {
        if (NativeBridge.nativeShouldFallbackOnDelegateReject()) {
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_REPLAY_DELEGATE_REJECTED,
              NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          return;
        }
        throw e;
      } finally {
        popActiveCerts(mark);
      }
    }

    @SuppressWarnings("unchecked")
    private List<X509Certificate> invokeDelegateHostCheck(
        X509Certificate[] targetChain, String authType, String host) throws CertificateException {
      if (delegate != null && hostCheckMethod != null) {
        try {
          Object res = hostCheckMethod.invoke(delegate, targetChain, authType, host);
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
        delegate.checkServerTrusted(targetChain, authType);
      }
      return Arrays.asList(targetChain);
    }

    /** Required by android.net.http.X509TrustManagerExtensions (Cronet / WebView / OkHttp). */
    public List<X509Certificate> checkServerTrusted(
        X509Certificate[] chain, String authType, String host) throws CertificateException {
      if (chain == null || chain.length == 0 || isReenteringCert(chain[0])) {
        return invokeDelegateHostCheck(chain, authType, host);
      }
      X509Certificate[] upstream = resolveUpstreamChain(chain, host);
      if (upstream == null) {
        if (isVerifiedFallback(chain, host)) {
          return Arrays.asList(chain);
        }
        return invokeDelegateHostCheck(chain, authType, host);
      }
      int mark = pushActiveCerts(chain[0], upstream[0]);
      try {
        List<X509Certificate> cleaned = invokeDelegateHostCheck(upstream, authType, host);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_REPLAY_DELEGATE_OK, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
        NativeBridge.nativeReportEvent(
            NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_OK);
        return (cleaned != null && !cleaned.isEmpty()) ? cleaned : Arrays.asList(upstream);
      } catch (CertificateException e) {
        if (NativeBridge.nativeShouldFallbackOnDelegateReject()) {
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_REPLAY_DELEGATE_REJECTED,
              NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          NativeBridge.nativeReportEvent(
              NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_REPLAY_DELEGATE_REJECTED);
          // Never return the MITM chain on fallback; always return the real upstream chain.
          return Arrays.asList(upstream);
        }
        throw e;
      } finally {
        popActiveCerts(mark);
      }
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
