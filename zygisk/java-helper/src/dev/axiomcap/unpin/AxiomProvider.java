package dev.axiomcap.unpin;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.Key;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.KeyStoreSpi;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.Security;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.util.Date;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

/**
 * Standard public java.security.Provider registered at priority 1 (zero ART private APIs):
 * 1. SSLContext (TLS/TLSv1.2/TLSv1.3/SSL/Default): wraps custom TrustManagers with AxiomTrustManager.
 * 2. KeyStore.AndroidCAStore: hides AxiomCapCa from Chromium/Cronet/WebView X509Util.isKnownRoot
 *    direct lookups while keeping it fully visible when TrustManagerFactory enumerates aliases().
 */
public final class AxiomProvider extends Provider {
  public static final String PROVIDER_NAME = "AxiomCapUnpin";
  private static final long serialVersionUID = 1L;
  private static final String[] SSL_ALGORITHMS = {"TLS", "TLSv1.2", "TLSv1.3", "SSL", "Default"};
  private static final AtomicBoolean APP_CONFIG_TRIGGERED = new AtomicBoolean(false);

  private static volatile String sAxiomCapCaSha256 = "";
  private static volatile String sAxiomCapCaSubjectHash = "";

  @SuppressWarnings("deprecation")
  private AxiomProvider() {
    super(PROVIDER_NAME, 3.0, "AxiomCap V3 TLS & AndroidCAStore Provider");
    for (final String alg : SSL_ALGORITHMS) {
      putService(
          new Service(this, "SSLContext", alg, AxiomSslContextSpi.class.getName(), null, null) {
            @Override
            public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
              return new AxiomSslContextSpi(alg);
            }
          });
    }
    putService(
        new Service(
            this, "KeyStore", "AndroidCAStore", AxiomAndroidCaStoreSpi.class.getName(), null, null) {
          @Override
          public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
            return new AxiomAndroidCaStoreSpi();
          }
        });
  }

  public static void install(String caSha256, String caSubjectHash) {
    sAxiomCapCaSha256 = caSha256 != null ? caSha256.toLowerCase(Locale.US) : "";
    sAxiomCapCaSubjectHash = caSubjectHash != null ? caSubjectHash.toLowerCase(Locale.US) : "";
    Security.removeProvider(PROVIDER_NAME);
    Security.insertProviderAt(new AxiomProvider(), 1);

    HostnameVerifier current = HttpsURLConnection.getDefaultHostnameVerifier();
    if (!(current instanceof AxiomHostnameVerifier)) {
      HttpsURLConnection.setDefaultHostnameVerifier(new AxiomHostnameVerifier(current));
    }
  }

  private static Provider findDelegateProvider(String type, String algorithm)
      throws NoSuchAlgorithmException {
    for (Provider p : Security.getProviders()) {
      if (PROVIDER_NAME.equals(p.getName())) continue;
      if (p.getService(type, algorithm) != null) return p;
    }
    throw new NoSuchAlgorithmException("No delegate provider for " + type + "." + algorithm);
  }

  private static String sha256Hex(byte[] data) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
      char[] hex = new char[digest.length * 2];
      final char[] digits = "0123456789abcdef".toCharArray();
      for (int i = 0; i < digest.length; i++) {
        int v = digest[i] & 0xFF;
        hex[i * 2] = digits[v >>> 4];
        hex[i * 2 + 1] = digits[v & 0x0F];
      }
      return new String(hex);
    } catch (NoSuchAlgorithmException e) {
      return "";
    }
  }

  public static final class AxiomSslContextSpi extends SSLContextSpi {
    private final String algorithm;
    private final SSLContext delegate;
    private volatile boolean initialized;

    AxiomSslContextSpi(String algorithm) throws NoSuchAlgorithmException {
      this.algorithm = algorithm;
      Provider p = findDelegateProvider("SSLContext", algorithm);
      this.delegate = SSLContext.getInstance(algorithm, p);
      if ("Default".equalsIgnoreCase(algorithm)) {
        this.initialized = true;
      }
    }

    private void ensureInitialized() {
      if (initialized) return;
      synchronized (this) {
        if (initialized) return;
        try {
          TrustManagerFactory tmf =
              TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
          tmf.init((KeyStore) null);
          delegate.init(null, AxiomTrustManager.wrapArray(tmf.getTrustManagers()), null);
          initialized = true;
        } catch (Throwable ignored) {
        }
      }
    }

    @Override
    protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr)
        throws KeyManagementException {
      if ("Default".equalsIgnoreCase(algorithm)) {
        // Default SSLContext cannot be re-initialized on Conscrypt; delegate directly.
        delegate.init(km, tm, sr);
        initialized = true;
        return;
      }
      TrustManager[] wrapped = tm;
      if (wrapped == null) {
        try {
          TrustManagerFactory tmf =
              TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
          tmf.init((KeyStore) null);
          wrapped = tmf.getTrustManagers();
        } catch (Throwable ignored) {
        }
      }
      delegate.init(km, AxiomTrustManager.wrapArray(wrapped), sr);
      initialized = true;
    }

    @Override
    protected SSLSocketFactory engineGetSocketFactory() {
      ensureInitialized();
      return delegate.getSocketFactory();
    }

    @Override
    protected SSLServerSocketFactory engineGetServerSocketFactory() {
      ensureInitialized();
      return delegate.getServerSocketFactory();
    }

    @Override
    protected SSLEngine engineCreateSSLEngine() {
      ensureInitialized();
      return delegate.createSSLEngine();
    }

    @Override
    protected SSLEngine engineCreateSSLEngine(String host, int port) {
      ensureInitialized();
      return delegate.createSSLEngine(host, port);
    }

    @Override
    protected SSLSessionContext engineGetServerSessionContext() {
      ensureInitialized();
      return delegate.getServerSessionContext();
    }

    @Override
    protected SSLSessionContext engineGetClientSessionContext() {
      ensureInitialized();
      return delegate.getClientSessionContext();
    }
  }

  public static final class AxiomAndroidCaStoreSpi extends KeyStoreSpi {
    private final KeyStore delegate;
    private volatile boolean aliasesEnumerated = false;

    AxiomAndroidCaStoreSpi() throws NoSuchAlgorithmException {
      try {
        Provider p = findDelegateProvider("KeyStore", "AndroidCAStore");
        this.delegate = KeyStore.getInstance("AndroidCAStore", p);
      } catch (KeyStoreException e) {
        throw new NoSuchAlgorithmException("AndroidCAStore unavailable", e);
      }
    }

    @Override
    public Key engineGetKey(String alias, char[] password)
        throws NoSuchAlgorithmException, UnrecoverableKeyException {
      try {
        return delegate.getKey(alias, password);
      } catch (KeyStoreException e) {
        return null;
      }
    }

    @Override
    public Certificate[] engineGetCertificateChain(String alias) {
      try {
        return delegate.getCertificateChain(alias);
      } catch (KeyStoreException e) {
        return null;
      }
    }

    @Override
    public Certificate engineGetCertificate(String alias) {
      Certificate cert;
      try {
        cert = delegate.getCertificate(alias);
      } catch (KeyStoreException e) {
        return null;
      }
      if (cert != null && !aliasesEnumerated && alias != null) {
        String subHash = sAxiomCapCaSubjectHash;
        String caSha = sAxiomCapCaSha256;
        if (!subHash.isEmpty()
            && !caSha.isEmpty()
            && alias.startsWith("system:" + subHash + ".")) {
          try {
            if (caSha.equals(sha256Hex(cert.getEncoded()))) {
              if (APP_CONFIG_TRIGGERED.compareAndSet(false, true)) {
                NativeBridge.nativeEnsureAppConfigWrapped();
              }
              NativeBridge.nativeReportEvent(
                  NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_ANDROID_CA_STORE_HIDE);
              return null;
            }
          } catch (Throwable ignored) {
          }
        }
      }
      return cert;
    }

    @Override
    public Date engineGetCreationDate(String alias) {
      try {
        return delegate.getCreationDate(alias);
      } catch (KeyStoreException e) {
        return null;
      }
    }

    @Override
    public void engineSetKeyEntry(String alias, Key key, char[] password, Certificate[] chain)
        throws KeyStoreException {
      delegate.setKeyEntry(alias, key, password, chain);
    }

    @Override
    public void engineSetKeyEntry(String alias, byte[] key, Certificate[] chain)
        throws KeyStoreException {
      delegate.setKeyEntry(alias, key, chain);
    }

    @Override
    public void engineSetCertificateEntry(String alias, Certificate cert) throws KeyStoreException {
      delegate.setCertificateEntry(alias, cert);
    }

    @Override
    public void engineDeleteEntry(String alias) throws KeyStoreException {
      delegate.deleteEntry(alias);
    }

    @Override
    public Enumeration<String> engineAliases() {
      aliasesEnumerated = true;
      try {
        return delegate.aliases();
      } catch (KeyStoreException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public boolean engineContainsAlias(String alias) {
      try {
        return delegate.containsAlias(alias);
      } catch (KeyStoreException e) {
        return false;
      }
    }

    @Override
    public int engineSize() {
      try {
        return delegate.size();
      } catch (KeyStoreException e) {
        return 0;
      }
    }

    @Override
    public boolean engineIsKeyEntry(String alias) {
      try {
        return delegate.isKeyEntry(alias);
      } catch (KeyStoreException e) {
        return false;
      }
    }

    @Override
    public boolean engineIsCertificateEntry(String alias) {
      try {
        return delegate.isCertificateEntry(alias);
      } catch (KeyStoreException e) {
        return false;
      }
    }

    @Override
    public String engineGetCertificateAlias(Certificate cert) {
      try {
        return delegate.getCertificateAlias(cert);
      } catch (KeyStoreException e) {
        return null;
      }
    }

    @Override
    public void engineStore(OutputStream stream, char[] password)
        throws IOException, NoSuchAlgorithmException, CertificateException {
      try {
        delegate.store(stream, password);
      } catch (KeyStoreException e) {
        throw new IOException(e);
      }
    }

    @Override
    public void engineLoad(InputStream stream, char[] password)
        throws IOException, NoSuchAlgorithmException, CertificateException {
      delegate.load(stream, password);
    }
  }
}
