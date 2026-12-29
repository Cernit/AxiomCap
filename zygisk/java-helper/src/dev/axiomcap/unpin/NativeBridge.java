package dev.axiomcap.unpin;

/**
 * Minimal JNI bridge for Layer 3 (Provider & ApplicationConfig wrapper).
 * Registered from native code via RegisterNatives; never loads external libraries.
 */
public final class NativeBridge {
  public static final int EVENT_JAVA_BYPASS = 2;
  public static final int EVENT_REPLAY_DELEGATE_OK = 7;
  public static final int EVENT_REPLAY_DELEGATE_REJECTED = 8;
  public static final int EVENT_JAVA_PROVIDER_FALLBACK = 10;

  public static final int DETAIL_ANDROID_CA_STORE_HIDE = 5;
  public static final int DETAIL_APP_CONFIG_WRAP = 6;
  public static final int DETAIL_PROVIDER_SSL_CONTEXT = 7;
  public static final int DETAIL_REPLAY_DELEGATE_OK = 9;
  public static final int DETAIL_REPLAY_DELEGATE_REJECTED = 10;
  public static final int DETAIL_JAVA_PROVIDER_FALLBACK = 12;

  private NativeBridge() {}

  /**
   * Verifies the leaf certificate DER against the active session HMAC-SHA256 key
   * (or live permissive lease).
   * Returns: 1 = allow, 0 = passthrough/deny, -1 = rejected mismatch/expired/bad MAC.
   */
  public static native int nativeEvaluateLeaf(byte[] leafDer, String host);

  /**
   * Verifies the leaf certificate DER against the active session HMAC-SHA256 key and returns
   * the authenticated upstream certificate chain DER array ([leaf, intermediate..., root?]),
   * or null if verification failed or no upstream chain is available.
   */
  public static native byte[][] nativeReplayChain(byte[] leafDer, String host);

  /**
   * Returns true only when live permissive mode is active OR explicit troubleshooting fallback
   * (replay_delegate_fallback=1) is enabled. Defaults to false in ca_bound mode to defeat
   * Canary Pin detection.
   */
  public static native boolean nativeShouldFallbackOnDelegateReject();

  /** Throttled runtime telemetry event report to companion. */
  public static native void nativeReportEvent(int eventType, int detailCode);

  /**
   * Synchronously ensures android.security.net.config.ApplicationConfig's default mTrustManager
   * is wrapped (executed on a clean native thread without App Java frames).
   */
  public static native boolean nativeEnsureAppConfigWrapped();

  /** Returns the latest active CA SHA-256 hex digest (hot-refreshed via SHM/companion). */
  public static native String nativeGetCaSha256();

  /** Returns the latest active CA 8-hex subject hash (hot-refreshed via SHM/companion). */
  public static native String nativeGetCaSubjectHash();
}
