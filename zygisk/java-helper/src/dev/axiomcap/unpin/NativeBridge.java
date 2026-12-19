package dev.axiomcap.unpin;

import java.lang.reflect.Method;

/**
 * JNI bridge registered by native java_hooks.cpp via RegisterNatives.
 */
public final class NativeBridge {
    public static final int EVENT_JAVA_BYPASS = 2;
    public static final int EVENT_CA_MISMATCH_REJECT = 4;
    public static final int EVENT_JAVA_DEGRADED = 6;

    public static final int LAYER_OK = 1;
    public static final int LAYER_FAILED = 2;
    public static final int LAYER_DEGRADED = 3;

    public static final int VERIFY_DENY = 0;
    public static final int VERIFY_ALLOW = 1;
    public static final int VERIFY_MISMATCH = -1;

    private NativeBridge() {}

    static native Object nativeHook(Method target, Object hooker, Method callback);

    static native boolean nativeDeoptimize(Method target);

    /**
     * Evaluates leaf DER against the process DebugCa (ECDSA P-256 + validity + optional SAN)
     * or active permissive capture lease. Returns VERIFY_ALLOW (1), VERIFY_DENY (0), or
     * VERIFY_MISMATCH (-1).
     */
    static native int nativeEvaluateLeaf(byte[] leafDer, String expectedSni);

    static native void nativeReportEvent(int eventType, int detailCode);

    /**
     * Queries Companion DEX cache for (pkg, versionCode, apkMtime).
     * Returns null on cache miss, "" on negative cache hit, or newline-separated entries on hit.
     */
    static native String nativeQueryDexCache(String pkg, long versionCode, long apkMtime);

    /**
     * Runs the bounded native C++ DEX scanner across the given APK paths.
     * Prefix "TIMEOUT\n" indicates the scan hit its wall-clock budget.
     */
    static native String nativeScanApks(String[] apkPaths, int timeoutMs);

    static native void nativeStoreDexCache(String pkg, long versionCode, long apkMtime, String wireEntries);

    static native void nativeUpdateJavaStatus(int javaStatus, int errorCode);
}
