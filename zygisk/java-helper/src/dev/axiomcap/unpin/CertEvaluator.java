package dev.axiomcap.unpin;

import android.net.Uri;
import android.net.http.SslCertificate;
import android.net.http.SslError;
import java.lang.reflect.Method;
import java.net.Socket;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;

/**
 * Evaluates peer leaf certificates through the native ECDSA P-256 DebugCa verifier
 * (and live permissive capture lease when explicitly enabled).
 */
public final class CertEvaluator {
    public static final int DETAIL_TRUST_MANAGER = 1;
    public static final int DETAIL_HOSTNAME_VERIFIER = 2;
    public static final int DETAIL_CONSCRYPT = 3;
    public static final int DETAIL_NSC = 4;
    public static final int DETAIL_WEBVIEW = 5;
    public static final int DETAIL_OKHTTP = 6;
    public static final int DETAIL_OKHTTP_OBFUSCATED = 7;
    public static final int DETAIL_THIRD_PARTY_SDK = 8;
    public static final int DETAIL_CRONET_JAVA = 9;

    private CertEvaluator() {}

    public static boolean allowDerAndReport(byte[] leafDer, String expectedSni, int detailCode) {
        if (leafDer == null || leafDer.length == 0) return false;
        try {
            int rc = NativeBridge.nativeEvaluateLeaf(leafDer, expectedSni);
            if (rc == NativeBridge.VERIFY_ALLOW) {
                NativeBridge.nativeReportEvent(NativeBridge.EVENT_JAVA_BYPASS, detailCode);
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean allowCertAndReport(Certificate cert, String expectedSni, int detailCode) {
        if (cert == null) return false;
        try {
            return allowDerAndReport(cert.getEncoded(), expectedSni, detailCode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean allowChainAndReport(X509Certificate[] chain, String expectedSni, int detailCode) {
        if (chain == null || chain.length == 0 || chain[0] == null) return false;
        return allowCertAndReport(chain[0], expectedSni, detailCode);
    }

    public static boolean allowListAndReport(List<?> certs, String expectedSni, int detailCode) {
        if (certs == null || certs.isEmpty()) return false;
        Object first = certs.get(0);
        if (first instanceof Certificate) {
            return allowCertAndReport((Certificate) first, expectedSni, detailCode);
        }
        return false;
    }

    /**
     * Extracts peer host from Socket without triggering any reverse DNS lookup.
     */
    public static String peerHostFromSocket(Socket socket) {
        if (socket instanceof SSLSocket) {
            try {
                SSLSession hs = ((SSLSocket) socket).getHandshakeSession();
                if (hs != null) {
                    String host = hs.getPeerHost();
                    if (host != null && !host.isEmpty()) return host;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static String peerHostFromEngine(SSLEngine engine) {
        if (engine == null) return null;
        try {
            String host = engine.getPeerHost();
            return (host != null && !host.isEmpty()) ? host : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean allowSslErrorAndReport(SslError error) {
        if (error == null) return false;
        try {
            SslCertificate sslCert = error.getCertificate();
            if (sslCert == null) return false;
            X509Certificate x509 = sslCert.getX509Certificate();
            if (x509 == null) return false;
            String host = null;
            String url = error.getUrl();
            if (url != null && !url.isEmpty()) {
                host = Uri.parse(url).getHost();
            }
            return allowCertAndReport(x509, host, DETAIL_WEBVIEW);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Extracts a certificate list from OkHttp check(String, List), check(String, Certificate[]),
     * check$okhttp(String, Function0), or an R8-obfuscated zero-arg supplier returning List.
     */
    public static List<?> extractCertsFromOkHttpArg(Object arg) {
        if (arg == null) return null;
        if (arg instanceof List<?>) {
            return (List<?>) arg;
        }
        if (arg instanceof Certificate[]) {
            return Arrays.asList((Certificate[]) arg);
        }
        // Standard Kotlin Function0.invoke()
        try {
            Method invoke = arg.getClass().getMethod("invoke");
            invoke.setAccessible(true);
            Object res = invoke.invoke(arg);
            if (res instanceof List<?>) {
                return (List<?>) res;
            }
            if (res instanceof Certificate[]) {
                return Arrays.asList((Certificate[]) res);
            }
        } catch (Throwable ignored) {
        }
        // Obfuscated R8 Function0: locate the unique 0-arg non-Object method returning Object/List.
        try {
            Method candidate = null;
            int matches = 0;
            for (Method m : arg.getClass().getDeclaredMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                if (m.isSynthetic() || m.isBridge()) continue;
                String name = m.getName();
                if ("toString".equals(name) || "hashCode".equals(name) || "getClass".equals(name)) {
                    continue;
                }
                Class<?> ret = m.getReturnType();
                if (ret == Object.class || List.class.isAssignableFrom(ret)) {
                    candidate = m;
                    matches++;
                }
            }
            if (matches == 1 && candidate != null) {
                candidate.setAccessible(true);
                Object res = candidate.invoke(arg);
                if (res instanceof List<?>) {
                    return (List<?>) res;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
