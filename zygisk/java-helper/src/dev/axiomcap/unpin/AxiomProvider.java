package dev.axiomcap.unpin;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.InvalidAlgorithmParameterException;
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
import javax.net.ssl.KeyManager;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.TrustManagerFactorySpi;

/**
 * Layer 3 JCA provider manager supporting two stealth modes:
 * - minimal (default on dynamic Conscrypt): leaves Priority-1 AndroidNSSP / AndroidOpenSSL
 *   completely untouched and never wraps HttpsURLConnection.defaultHostnameVerifier; optionally
 *   replaces only the single-service AndroidCAStore provider in-place (preserving its exact name
 *   and Security.getProviders() position) to hide the local CA from X509Util.isKnownRoot.
 * - full (fallback for static libjavacrypto / BCJSSE): installs a sanitized priority-1 SSLContext
 *   and TrustManagerFactory provider in addition to the in-place AndroidCAStore proxy.
 */
public final class AxiomProvider extends Provider {
  public static final String PROVIDER_NAME = "PlatformTLS";
  private static final String ANDROID_CA_STORE = "AndroidCAStore";
  private static final long serialVersionUID = 1L;
  private static final String[] SSL_ALGORITHMS = {"TLS", "TLSv1.2", "TLSv1.3", "SSL", "Default"};
  private static final String[] TMF_ALGORITHMS = {"PKIX", "X509"};

  private static volatile boolean sFullModeActive = false;
  private static volatile Provider sOrigAndroidCaStoreProvider = null;

  private static volatile String sLocalCaSha256 = "";
  private static volatile String sLocalCaSubjectHash = "";

  @SuppressWarnings("deprecation")
  private AxiomProvider() {
    super(PROVIDER_NAME, 1.0, "Platform TLS Provider");
    for (final String alg : SSL_ALGORITHMS) {
      putService(
          new Service(this, "SSLContext", alg, AxiomSslContextSpi.class.getName(), null, null) {
            @Override
            public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
              return new AxiomSslContextSpi(alg);
            }
          });
    }
    for (final String alg : TMF_ALGORITHMS) {
      putService(
          new Service(
              this,
              "TrustManagerFactory",
              alg,
              AxiomTrustManagerFactorySpi.class.getName(),
              null,
              null) {
            @Override
            public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
              return new AxiomTrustManagerFactorySpi(alg);
            }
          });
    }
  }

  /**
   * Single-service in-place proxy for KeyStore.AndroidCAStore keeping the original provider name
   * and position in Security.getProviders() while delegating to the saved original provider.
   */
  public static final class CaStoreProxyProvider extends Provider {
    private static final long serialVersionUID = 1L;

    @SuppressWarnings("deprecation")
    CaStoreProxyProvider(Provider orig) {
      super(
          ANDROID_CA_STORE,
          orig != null ? orig.getVersion() : 1.0,
          orig != null ? orig.getInfo() : "Android CA Store");
      putService(
          new Service(
              this, "KeyStore", ANDROID_CA_STORE, AxiomAndroidCaStoreSpi.class.getName(), null, null) {
            @Override
            public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
              return new AxiomAndroidCaStoreSpi();
            }
          });
    }
  }

  public static void installMode(
      String caSha256, String caSubjectHash, boolean minimal, boolean installCaStoreProxy) {
    sLocalCaSha256 = caSha256 != null ? caSha256.toLowerCase(Locale.US) : "";
    sLocalCaSubjectHash = caSubjectHash != null ? caSubjectHash.toLowerCase(Locale.US) : "";
    synchronized (AxiomProvider.class) {
      if (minimal) {
        sFullModeActive = false;
        Security.removeProvider(PROVIDER_NAME);
      } else {
        sFullModeActive = true;
        Security.removeProvider(PROVIDER_NAME);
        Security.insertProviderAt(new AxiomProvider(), 1);
      }
      if (installCaStoreProxy && !sLocalCaSha256.isEmpty() && !sLocalCaSubjectHash.isEmpty()) {
        installAndroidCaStoreProxyLocked();
      }
    }
  }

  public static void install(String caSha256, String caSubjectHash) {
    installMode(caSha256, caSubjectHash, false, true);
  }

  public static void downgradeToMinimal() {
    synchronized (AxiomProvider.class) {
      sFullModeActive = false;
      Security.removeProvider(PROVIDER_NAME);
    }
  }

  private static void installAndroidCaStoreProxyLocked() {
    Provider[] providers = Security.getProviders();
    if (providers == null) return;
    int pos = -1;
    Provider existing = null;
    for (int i = 0; i < providers.length; i++) {
      if (ANDROID_CA_STORE.equals(providers[i].getName())) {
        pos = i + 1;  // Security.insertProviderAt uses 1-based position.
        existing = providers[i];
        break;
      }
    }
    if (existing == null) return;
    if (existing instanceof CaStoreProxyProvider) return;
    if (sOrigAndroidCaStoreProvider == null) {
      sOrigAndroidCaStoreProvider = existing;
    }
    Security.removeProvider(ANDROID_CA_STORE);
    Security.insertProviderAt(new CaStoreProxyProvider(sOrigAndroidCaStoreProvider), pos);
  }

  public static void ensureTopPriority() {
    if (!sFullModeActive) return;
    Provider[] providers = Security.getProviders();
    if (providers != null && providers.length > 0 && !PROVIDER_NAME.equals(providers[0].getName())) {
      synchronized (AxiomProvider.class) {
        if (!sFullModeActive) return;
        providers = Security.getProviders();
        if (providers != null
            && providers.length > 0
            && !PROVIDER_NAME.equals(providers[0].getName())) {
          Provider existing = Security.getProvider(PROVIDER_NAME);
          if (existing != null) {
            Security.removeProvider(PROVIDER_NAME);
            Security.insertProviderAt(existing, 1);
          } else {
            Security.insertProviderAt(new AxiomProvider(), 1);
          }
        }
      }
    }
  }

  private static void ensureAppConfigWrappedSync() {
    // Always verify the current ApplicationConfig instance via JNI (the native side
    // fast-paths in ~1us when unchanged and re-wraps if handleNewApplication() replaced it).
    try {
      NativeBridge.nativeEnsureAppConfigWrapped();
    } catch (Throwable ignored) {
    }
  }

  private static String currentCaSha256() {
    try {
      String live = NativeBridge.nativeGetCaSha256();
      if (live != null && !live.isEmpty()) {
        String lower = live.toLowerCase(Locale.US);
        sLocalCaSha256 = lower;
        return lower;
      }
    } catch (Throwable ignored) {
    }
    return sLocalCaSha256;
  }

  private static String currentCaSubjectHash() {
    try {
      String live = NativeBridge.nativeGetCaSubjectHash();
      if (live != null && !live.isEmpty()) {
        String lower = live.toLowerCase(Locale.US);
        sLocalCaSubjectHash = lower;
        return lower;
      }
    } catch (Throwable ignored) {
    }
    return sLocalCaSubjectHash;
  }

  private static boolean isX509UtilKnownRootCaller() {
    StackTraceElement[] trace = Thread.currentThread().getStackTrace();
    if (trace == null) return false;
    for (StackTraceElement frame : trace) {
      if (frame == null) continue;
      String cls = frame.getClassName();
      if (cls != null && cls.contains("X509Util") && "isKnownRoot".equals(frame.getMethodName())) {
        return true;
      }
    }
    return false;
  }

  private static Provider findDelegateProvider(String type, String algorithm)
      throws NoSuchAlgorithmException {
    if ("KeyStore".equals(type) && ANDROID_CA_STORE.equals(algorithm)) {
      Provider orig = sOrigAndroidCaStoreProvider;
      if (orig != null) return orig;
    }
    for (Provider p : Security.getProviders()) {
      if (PROVIDER_NAME.equals(p.getName()) || p instanceof CaStoreProxyProvider) continue;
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
      ensureAppConfigWrappedSync();
      SSLContext ctx;
      if ("Default".equalsIgnoreCase(algorithm)) {
        try {
          Provider p = findDelegateProvider("SSLContext", "TLS");
          ctx = SSLContext.getInstance("TLS", p);
        } catch (NoSuchAlgorithmException e) {
          Provider p = findDelegateProvider("SSLContext", algorithm);
          ctx = SSLContext.getInstance(algorithm, p);
          this.initialized = true;
        }
      } else {
        Provider p = findDelegateProvider("SSLContext", algorithm);
        ctx = SSLContext.getInstance(algorithm, p);
      }
      this.delegate = ctx;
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
      ensureAppConfigWrappedSync();
      if ("Default".equalsIgnoreCase(algorithm)) {
        throw new KeyManagementException("Default SSLContext is initialized automatically");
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

  public static final class AxiomTrustManagerFactorySpi extends TrustManagerFactorySpi {
    private final TrustManagerFactory delegate;

    AxiomTrustManagerFactorySpi(String algorithm) throws NoSuchAlgorithmException {
      ensureAppConfigWrappedSync();
      Provider p = findDelegateProvider("TrustManagerFactory", algorithm);
      this.delegate = TrustManagerFactory.getInstance(algorithm, p);
    }

    @Override
    protected void engineInit(KeyStore ks) throws KeyStoreException {
      delegate.init(ks);
    }

    @Override
    protected void engineInit(ManagerFactoryParameters spec)
        throws InvalidAlgorithmParameterException {
      delegate.init(spec);
    }

    @Override
    protected TrustManager[] engineGetTrustManagers() {
      return AxiomTrustManager.wrapArray(delegate.getTrustManagers());
    }
  }

  public static final class AxiomAndroidCaStoreSpi extends KeyStoreSpi {
    private final KeyStore delegate;
    private volatile boolean aliasesEnumerated = false;

    AxiomAndroidCaStoreSpi() throws NoSuchAlgorithmException {
      try {
        Provider p = findDelegateProvider("KeyStore", ANDROID_CA_STORE);
        this.delegate = KeyStore.getInstance(ANDROID_CA_STORE, p);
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
      if (cert != null && alias != null) {
        String subHash = currentCaSubjectHash();
        String caSha = currentCaSha256();
        if (!subHash.isEmpty()
            && !caSha.isEmpty()
            && alias.startsWith("system:" + subHash + ".")) {
          try {
            if (caSha.equals(sha256Hex(cert.getEncoded()))) {
              if (!aliasesEnumerated || isX509UtilKnownRootCaller()) {
                ensureAppConfigWrappedSync();
                NativeBridge.nativeReportEvent(
                    NativeBridge.EVENT_JAVA_BYPASS, NativeBridge.DETAIL_ANDROID_CA_STORE_HIDE);
                return null;
              }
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
      ensureAppConfigWrappedSync();
      delegate.load(stream, password);
    }
  }
}
