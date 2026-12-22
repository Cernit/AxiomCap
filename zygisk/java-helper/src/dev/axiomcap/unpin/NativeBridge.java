package dev.axiomcap.unpin;

/**
 * Minimal JNI bridge for Layer 3 (AxiomProvider & ApplicationConfig wrapper).
 * Registered from native code via RegisterNatives; never loads external libraries.
 */
public final class NativeBridge {
  public static final int EVENT_JAVA_BYPASS = 2;
  public static final int DETAIL_ANDROID_CA_STORE_HIDE = 5;
  public static final int DETAIL_APP_CONFIG_WRAP = 6;
  public static final int DETAIL_PROVIDER_SSL_CONTEXT = 7;

  private NativeBridge() {}

  /**
   * Verifies the leaf certificate DER against the active session HMAC-SHA256 key
   * (or live permissive lease).
   * Returns: 1 = allow, 0 = passthrough/deny, -1 = rejected mismatch/expired/bad MAC.
   */
  public static native int nativeEvaluateLeaf(byte[] leafDer, String host);

  /** Throttled runtime telemetry event report to companion. */
  public static native void nativeReportEvent(int eventType, int detailCode);

  /**
   * Synchronously ensures android.security.net.config.ApplicationConfig's default mTrustManager
   * is wrapped with AxiomTrustManager (executed on a clean native thread without
   * App Java frames to avoid hidden-API restrictions).
   * Returns true once wrapped; callers may retry when false (e.g. before ApplicationConfig init).
   */
  public static native boolean nativeEnsureAppConfigWrapped();

  /** Returns the latest active AxiomCapCa SHA-256 hex digest (hot-refreshed via companion). */
  public static native String nativeGetCaSha256();

  /** Returns the latest active AxiomCapCa 8-hex subject hash (hot-refreshed via companion). */
  public static native String nativeGetCaSubjectHash();
}
