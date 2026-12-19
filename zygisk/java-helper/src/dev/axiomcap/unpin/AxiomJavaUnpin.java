package dev.axiomcap.unpin;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.http.SslError;
import android.util.Log;
import android.webkit.SslErrorHandler;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Two-stage ART/Java SSL unpinning orchestrator (Phase 2).
 *
 * Stage A (Boot ClassLoader, invoked from postAppSpecialize):
 *   - SSLContext.init (wraps X509TrustManager & X509ExtendedTrustManager)
 *   - HttpsURLConnection.setHostnameVerifier / setDefaultHostnameVerifier
 *   - com.android.org.conscrypt.TrustManagerImpl.checkTrustedRecursive
 *   - android.security.net.config.NetworkSecurityTrustManager.checkPins
 *   - WebViewClient.onReceivedSslError (+ WebView.setWebViewClient dynamic subclass hooking)
 *   - Application.attach / Instrumentation.callApplicationOnCreate -> triggers Stage B
 *
 * Stage B (App ClassLoader, invoked once per app ClassLoader):
 *   - okhttp3.CertificatePinner.check / check$okhttp / OkHttpClient$Builder.hostnameVerifier
 *   - com.squareup.okhttp.CertificatePinner (OkHttp 2.x)
 *   - TrustKit, Appmattus CertificateTransparency, org.chromium.net.X509Util, org.conscrypt
 *   - Bounded obfuscated OkHttp DEX scanner with Companion cache (M2.4)
 */
public final class AxiomJavaUnpin {
    private static final String TAG = "AxiomJavaHooks";
    private static final int DEX_SCAN_TIMEOUT_MS = 300;

    // Keep strong references to installed hookers so GC never collects them.
    private static final List<MethodHooker> INSTALLED = Collections.synchronizedList(new ArrayList<MethodHooker>());
    private static final Set<Class<?>> HOOKED_WEBVIEW_CLIENTS =
            Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());
    private static final Set<ClassLoader> HOOKED_LOADERS =
            Collections.newSetFromMap(new ConcurrentHashMap<ClassLoader, Boolean>());
    private static final Set<String> HOOKED_METHODS =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static volatile String sPackageName = "";

    private AxiomJavaUnpin() {}

    private static boolean recordHook(Method target, MethodHooker.HookCallback cb) {
        if (target == null) return false;
        String key = target.getDeclaringClass().getName() + "#" + target.getName() +
                Arrays.toString(target.getParameterTypes());
        if (!HOOKED_METHODS.add(key)) {
            return true;
        }
        MethodHooker h = MethodHooker.install(target, cb);
        if (h == null) {
            HOOKED_METHODS.remove(key);
            return false;
        }
        INSTALLED.add(h);
        return true;
    }

    /**
     * Stage A: installs Boot ClassLoader hooks. Returns count of successfully installed hooks.
     */
    public static int installStageA(String packageName) {
        sPackageName = (packageName != null) ? packageName : "";
        int count = 0;

        if (hookSslContextInit()) count++;
        if (hookHttpsUrlConnectionVerifiers()) count++;
        if (hookConscryptTrustManager(null, "com.android.org.conscrypt.TrustManagerImpl")) count++;
        if (hookNetworkSecurityCheckPins()) count++;
        if (hookWebViewSslError()) count++;
        hookAppStartupTriggers();

        Log.i(TAG, "Stage A installed " + count + " boot hook groups for " + sPackageName);
        return count;
    }

    private static boolean hookSslContextInit() {
        try {
            Method m = SSLContext.class.getDeclaredMethod(
                    "init", KeyManager[].class, TrustManager[].class, SecureRandom.class);
            return recordHook(m, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 4 && args[2] instanceof TrustManager[]) {
                        TrustManager[] orig = (TrustManager[]) args[2];
                        TrustManager[] wrapped = wrapTrustManagers(orig);
                        return hooker.invokeBackupWithParams(args[0], args[1], wrapped, args[3]);
                    }
                    return hooker.invokeBackup(args);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "SSLContext.init hook skipped: " + t.getMessage());
            return false;
        }
    }

    public static TrustManager[] wrapTrustManagers(TrustManager[] orig) {
        if (orig == null) return null;
        TrustManager[] copy = new TrustManager[orig.length];
        for (int i = 0; i < orig.length; i++) {
            TrustManager tm = orig[i];
            if (tm instanceof AxiomExtendedTrustManager || tm instanceof AxiomTrustManager) {
                copy[i] = tm;
            } else if (tm instanceof X509ExtendedTrustManager) {
                copy[i] = new AxiomExtendedTrustManager((X509ExtendedTrustManager) tm);
            } else if (tm instanceof X509TrustManager) {
                copy[i] = new AxiomTrustManager((X509TrustManager) tm);
            } else {
                copy[i] = tm;
            }
        }
        return copy;
    }

    public static HostnameVerifier wrapHostnameVerifier(HostnameVerifier orig) {
        if (orig == null || orig instanceof AxiomHostnameVerifier) return orig;
        return new AxiomHostnameVerifier(orig);
    }

    private static boolean hookHttpsUrlConnectionVerifiers() {
        boolean any = false;
        MethodHooker.HookCallback instanceHvCallback = new MethodHooker.HookCallback() {
            @Override
            public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                if (args != null && args.length >= 2 && args[1] instanceof HostnameVerifier) {
                    return hooker.invokeBackupWithParams(args[0], wrapHostnameVerifier((HostnameVerifier) args[1]));
                }
                return hooker.invokeBackup(args);
            }
        };

        try {
            Method m = HttpsURLConnection.class.getDeclaredMethod("setHostnameVerifier", HostnameVerifier.class);
            if (recordHook(m, instanceHvCallback)) {
                any = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "HttpsURLConnection.setHostnameVerifier skipped: " + t.getMessage());
        }

        // Android's built-in HttpsURLConnection implementation (DelegatingHttpsURLConnection /
        // HttpsURLConnectionImpl / internal OkHttpClient) overrides setHostnameVerifier without
        // calling super.setHostnameVerifier.
        String[] androidHucClasses = new String[] {
            "com.android.okhttp.internal.huc.DelegatingHttpsURLConnection",
            "com.android.okhttp.internal.huc.HttpsURLConnectionImpl",
            "com.android.okhttp.OkHttpClient",
        };
        for (String clsName : androidHucClasses) {
            try {
                Class<?> cls = Class.forName(clsName);
                Method m = cls.getDeclaredMethod("setHostnameVerifier", HostnameVerifier.class);
                if (recordHook(m, instanceHvCallback)) {
                    any = true;
                }
            } catch (Throwable ignored) {
            }
        }

        try {
            Method m = HttpsURLConnection.class.getDeclaredMethod("setDefaultHostnameVerifier", HostnameVerifier.class);
            if (recordHook(m, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 1 && args[0] instanceof HostnameVerifier) {
                        return hooker.invokeBackupWithParams(null, wrapHostnameVerifier((HostnameVerifier) args[0]));
                    }
                    return hooker.invokeBackup(args);
                }
            })) {
                any = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "HttpsURLConnection.setDefaultHostnameVerifier skipped: " + t.getMessage());
        }
        return any;
    }

    private static boolean hookConscryptTrustManager(ClassLoader loader, String className) {
        try {
            Class<?> cls = (loader == null) ? Class.forName(className) : Class.forName(className, false, loader);
            boolean any = false;
            for (Method m : cls.getDeclaredMethods()) {
                if (!"checkTrustedRecursive".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length < 5 || p[0] != X509Certificate[].class) continue;

                // Locate String host and boolean clientAuth indices dynamically across Android 10-17.
                int hostIdx = -1;
                int clientAuthIdx = -1;
                for (int i = 1; i < p.length; i++) {
                    if (hostIdx < 0 && p[i] == String.class) hostIdx = i;
                    if (clientAuthIdx < 0 && (p[i] == boolean.class || p[i] == Boolean.class)) {
                        clientAuthIdx = i;
                    }
                }
                final int argHostPos = (hostIdx >= 0) ? (hostIdx + 1) : -1;
                final int argClientAuthPos = (clientAuthIdx >= 0) ? (clientAuthIdx + 1) : -1;

                if (recordHook(m, new MethodHooker.HookCallback() {
                    @Override
                    public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                        if (args != null && args.length >= 2 && args[1] instanceof X509Certificate[]) {
                            boolean clientAuth = argClientAuthPos >= 0 && argClientAuthPos < args.length &&
                                    Boolean.TRUE.equals(args[argClientAuthPos]);
                            if (!clientAuth) {
                                X509Certificate[] certs = (X509Certificate[]) args[1];
                                String host = (argHostPos >= 0 && argHostPos < args.length && args[argHostPos] instanceof String)
                                        ? (String) args[argHostPos]
                                        : null;
                                if (CertEvaluator.allowChainAndReport(certs, host, CertEvaluator.DETAIL_CONSCRYPT)) {
                                    return new ArrayList<X509Certificate>(Arrays.asList(certs));
                                }
                            }
                        }
                        return hooker.invokeBackup(args);
                    }
                })) {
                    any = true;
                }
            }
            return any;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hookNetworkSecurityCheckPins() {
        try {
            Class<?> cls = Class.forName("android.security.net.config.NetworkSecurityTrustManager");
            Method m = cls.getDeclaredMethod("checkPins", List.class);
            return recordHook(m, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 2 && args[1] instanceof List<?>) {
                        if (CertEvaluator.allowListAndReport((List<?>) args[1], null, CertEvaluator.DETAIL_NSC)) {
                            return null;
                        }
                    }
                    return hooker.invokeBackup(args);
                }
            });
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hookWebViewClientClass(Class<?> cls) {
        if (cls == null || !HOOKED_WEBVIEW_CLIENTS.add(cls)) return false;
        try {
            Method m = cls.getDeclaredMethod(
                    "onReceivedSslError", WebView.class, SslErrorHandler.class, SslError.class);
            return recordHook(m, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 4 &&
                            args[2] instanceof SslErrorHandler && args[3] instanceof SslError) {
                        if (CertEvaluator.allowSslErrorAndReport((SslError) args[3])) {
                            ((SslErrorHandler) args[2]).proceed();
                            return null;
                        }
                    }
                    return hooker.invokeBackup(args);
                }
            });
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hookWebViewSslError() {
        boolean baseHooked = hookWebViewClientClass(WebViewClient.class);
        try {
            Method setClient = WebView.class.getDeclaredMethod("setWebViewClient", WebViewClient.class);
            recordHook(setClient, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 2 && args[1] instanceof WebViewClient) {
                        Class<?> sub = args[1].getClass();
                        while (sub != null && sub != WebViewClient.class && sub != Object.class) {
                            hookWebViewClientClass(sub);
                            sub = sub.getSuperclass();
                        }
                    }
                    return hooker.invokeBackup(args);
                }
            });
        } catch (Throwable ignored) {
        }
        return baseHooked;
    }

    private static void hookAppStartupTriggers() {
        // Primary trigger: Application.attach(Context) fires before attachBaseContext,
        // ContentProvider.onCreate, and Application.onCreate.
        try {
            Method attach = Application.class.getDeclaredMethod("attach", Context.class);
            recordHook(attach, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    Object res = hooker.invokeBackup(args);
                    if (args != null && args.length >= 2 && args[0] instanceof Application) {
                        triggerStageBFromApplication((Application) args[0], args[1] instanceof Context ? (Context) args[1] : null);
                    }
                    return res;
                }
            });
        } catch (Throwable ignored) {
        }

        // Secondary trigger: Instrumentation.callApplicationOnCreate(Application) (public SDK API).
        try {
            Class<?> instr = Class.forName("android.app.Instrumentation");
            Method callOnCreate = instr.getDeclaredMethod("callApplicationOnCreate", Application.class);
            recordHook(callOnCreate, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 2 && args[1] instanceof Application) {
                        Application app = (Application) args[1];
                        triggerStageBFromApplication(app, app.getBaseContext());
                    }
                    return hooker.invokeBackup(args);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void triggerStageBFromApplication(Application app, Context baseCtx) {
        if (app == null) return;
        try {
            ClassLoader cl = app.getClassLoader();
            if (cl == null && baseCtx != null) cl = baseCtx.getClassLoader();
            if (cl == null) return;

            Context ctx = (baseCtx != null) ? baseCtx : app;
            String pkg = sPackageName;
            if (pkg == null || pkg.isEmpty()) {
                pkg = ctx.getPackageName();
            }
            long versionCode = 0L;
            long apkMtime = 0L;
            List<String> apkPaths = new ArrayList<String>();
            try {
                ApplicationInfo ai = ctx.getApplicationInfo();
                if (ai != null) {
                    if (ai.sourceDir != null && !ai.sourceDir.isEmpty()) {
                        apkPaths.add(ai.sourceDir);
                        apkMtime = new File(ai.sourceDir).lastModified() / 1000L;
                    }
                    if (ai.splitSourceDirs != null) {
                        for (String split : ai.splitSourceDirs) {
                            if (split != null && !split.isEmpty()) apkPaths.add(split);
                        }
                    }
                }
                PackageManager pm = ctx.getPackageManager();
                if (pm != null && pkg != null && !pkg.isEmpty()) {
                    PackageInfo pi = pm.getPackageInfo(pkg, 0);
                    if (pi != null) {
                        versionCode = pi.getLongVersionCode();
                    }
                }
            } catch (Throwable ignored) {
            }

            installStageB(cl, pkg, versionCode, apkMtime, apkPaths.toArray(new String[0]));
        } catch (Throwable t) {
            Log.w(TAG, "Stage B trigger error: " + t.getMessage());
        }
    }

    /**
     * Stage B: installs App ClassLoader hooks (OkHttp, third-party pinning SDKs, and bounded
     * obfuscated OkHttp DEX scanner fallback when standard okhttp3.CertificatePinner is absent).
     */
    public static int installStageB(
            ClassLoader appClassLoader,
            String packageName,
            long versionCode,
            long apkMtime,
            String[] apkPaths) {
        if (appClassLoader == null) return 0;
        if (!HOOKED_LOADERS.add(appClassLoader)) return 0;

        int count = 0;
        boolean standardOkHttpFound = false;

        // 1. Standard OkHttp 3.x / 4.x / 5.x
        int ok3 = hookOkHttp3(appClassLoader);
        if (ok3 > 0) {
            standardOkHttpFound = true;
            count += ok3;
        }
        // 2. Legacy OkHttp 2.x
        count += hookOkHttp2(appClassLoader);
        // 3. Common third-party pinning SDKs
        count += hookTrustKit(appClassLoader);
        count += hookCertificateTransparency(appClassLoader);
        count += hookChromiumX509Util(appClassLoader);
        if (hookConscryptTrustManager(appClassLoader, "org.conscrypt.TrustManagerImpl")) count++;

        // 4. Phase 2.2 (M2.4): Bounded obfuscated OkHttp DEX scanner fallback
        if (!standardOkHttpFound && apkPaths != null && apkPaths.length > 0) {
            count += hookObfuscatedOkHttp(appClassLoader, packageName, versionCode, apkMtime, apkPaths);
        }

        Log.i(TAG, "Stage B installed " + count + " app-layer hooks for " + packageName);
        return count;
    }

    private static int hookOkHttp3(ClassLoader cl) {
        int hooked = 0;
        try {
            Class<?> pinner = Class.forName("okhttp3.CertificatePinner", false, cl);
            for (Method m : pinner.getDeclaredMethods()) {
                String name = m.getName();
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 2 || params[0] != String.class) continue;
                boolean isCheck = "check".equals(name) || "check$okhttp".equals(name);
                if (!isCheck) continue;
                if (hookOkHttpCheckMethod(m, CertEvaluator.DETAIL_OKHTTP)) {
                    hooked++;
                }
            }
        } catch (Throwable ignored) {
        }

        // Also wrap custom HostnameVerifier passed to OkHttpClient.Builder.hostnameVerifier(...)
        try {
            Class<?> builderCls = Class.forName("okhttp3.OkHttpClient$Builder", false, cl);
            Method hv = builderCls.getDeclaredMethod("hostnameVerifier", HostnameVerifier.class);
            if (recordHook(hv, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 2 && args[1] instanceof HostnameVerifier) {
                        return hooker.invokeBackupWithParams(args[0], wrapHostnameVerifier((HostnameVerifier) args[1]));
                    }
                    return hooker.invokeBackup(args);
                }
            })) {
                hooked++;
            }
        } catch (Throwable ignored) {
        }
        return hooked;
    }

    private static int hookOkHttp2(ClassLoader cl) {
        int hooked = 0;
        try {
            Class<?> pinner = Class.forName("com.squareup.okhttp.CertificatePinner", false, cl);
            for (Method m : pinner.getDeclaredMethods()) {
                if (!"check".equals(m.getName())) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 2 || params[0] != String.class) continue;
                if (hookOkHttpCheckMethod(m, CertEvaluator.DETAIL_OKHTTP)) {
                    hooked++;
                }
            }
        } catch (Throwable ignored) {
        }
        return hooked;
    }

    private static boolean hookOkHttpCheckMethod(Method target, final int detailCode) {
        final int argOffset = Modifier.isStatic(target.getModifiers()) ? 0 : 1;
        return recordHook(target, new MethodHooker.HookCallback() {
            @Override
            public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                if (args != null && args.length >= argOffset + 2 && args[argOffset] instanceof String) {
                    String hostname = (String) args[argOffset];
                    List<?> certs = CertEvaluator.extractCertsFromOkHttpArg(args[argOffset + 1]);
                    if (CertEvaluator.allowListAndReport(certs, hostname, detailCode)) {
                        return null;
                    }
                }
                return hooker.invokeBackup(args);
            }
        });
    }

    private static int hookTrustKit(ClassLoader cl) {
        int hooked = 0;
        try {
            Class<?> tmCls = Class.forName("com.datatheorem.android.trustkit.pinning.PinningTrustManager", false, cl);
            for (Method m : tmCls.getDeclaredMethods()) {
                if (!"checkServerTrusted".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length >= 2 && p[0] == X509Certificate[].class) {
                    final boolean hasHost = p.length >= 3 && p[2] == String.class;
                    final boolean returnsList = List.class.isAssignableFrom(m.getReturnType());
                    if (recordHook(m, new MethodHooker.HookCallback() {
                        @Override
                        public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                            if (args != null && args.length >= 2 && args[1] instanceof X509Certificate[]) {
                                X509Certificate[] chain = (X509Certificate[]) args[1];
                                String host = (hasHost && args.length >= 4 && args[3] instanceof String)
                                        ? (String) args[3]
                                        : null;
                                if (CertEvaluator.allowChainAndReport(chain, host, CertEvaluator.DETAIL_THIRD_PARTY_SDK)) {
                                    return returnsList ? Arrays.asList(chain) : null;
                                }
                            }
                            return hooker.invokeBackup(args);
                        }
                    })) {
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return hooked;
    }

    private static int hookCertificateTransparency(ClassLoader cl) {
        int hooked = 0;
        // 1. CertificateTransparencyTrustManager
        try {
            Class<?> tmCls = Class.forName(
                    "com.appmattus.certificatetransparency.internal.verifier.CertificateTransparencyTrustManager",
                    false, cl);
            for (Method m : tmCls.getDeclaredMethods()) {
                if (!"checkServerTrusted".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length >= 2 && p[0] == X509Certificate[].class) {
                    final boolean hasHost = p.length >= 3 && p[2] == String.class;
                    final boolean returnsList = List.class.isAssignableFrom(m.getReturnType());
                    if (recordHook(m, new MethodHooker.HookCallback() {
                        @Override
                        public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                            if (args != null && args.length >= 2 && args[1] instanceof X509Certificate[]) {
                                X509Certificate[] chain = (X509Certificate[]) args[1];
                                String host = (hasHost && args.length >= 4 && args[3] instanceof String)
                                        ? (String) args[3]
                                        : null;
                                if (CertEvaluator.allowChainAndReport(chain, host, CertEvaluator.DETAIL_THIRD_PARTY_SDK)) {
                                    return returnsList ? Arrays.asList(chain) : null;
                                }
                            }
                            return hooker.invokeBackup(args);
                        }
                    })) {
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. CertificateTransparencyHostnameVerifier
        try {
            Class<?> hvCls = Class.forName(
                    "com.appmattus.certificatetransparency.internal.verifier.CertificateTransparencyHostnameVerifier",
                    false, cl);
            Method m = hvCls.getDeclaredMethod("verify", String.class, SSLSession.class);
            if (recordHook(m, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 3 && args[1] instanceof String && args[2] instanceof SSLSession) {
                        String host = (String) args[1];
                        try {
                            Certificate[] peers = ((SSLSession) args[2]).getPeerCertificates();
                            if (peers != null && peers.length > 0 &&
                                    CertEvaluator.allowCertAndReport(peers[0], host, CertEvaluator.DETAIL_THIRD_PARTY_SDK)) {
                                return Boolean.TRUE;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    return hooker.invokeBackup(args);
                }
            })) {
                hooked++;
            }
        } catch (Throwable ignored) {
        }
        return hooked;
    }

    private static int hookChromiumX509Util(ClassLoader cl) {
        try {
            Class<?> x509Util = Class.forName("org.chromium.net.X509Util", false, cl);
            final Class<?> resultCls = Class.forName("org.chromium.net.AndroidCertVerifyResult", false, cl);
            final Constructor<?> resultCtor = resultCls.getDeclaredConstructor(int.class);
            resultCtor.setAccessible(true);
            Method verify = x509Util.getDeclaredMethod(
                    "verifyServerCertificates", byte[][].class, String.class, String.class);
            if (recordHook(verify, new MethodHooker.HookCallback() {
                @Override
                public Object invoke(MethodHooker hooker, Object[] args) throws Throwable {
                    if (args != null && args.length >= 3 && args[0] instanceof byte[][]) {
                        byte[][] chain = (byte[][]) args[0];
                        String host = (args[2] instanceof String) ? (String) args[2] : null;
                        if (chain.length > 0 &&
                                CertEvaluator.allowDerAndReport(chain[0], host, CertEvaluator.DETAIL_CRONET_JAVA)) {
                            return resultCtor.newInstance(0);  // CertVerifyStatusAndroid.OK == 0
                        }
                    }
                    return hooker.invokeBackup(args);
                }
            })) {
                return 1;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    public static int installObfuscatedOkHttp(
            ClassLoader cl,
            String packageName,
            long versionCode,
            long apkMtime,
            String[] apkPaths) {
        return hookObfuscatedOkHttp(cl, packageName, versionCode, apkMtime, apkPaths);
    }

    private static int hookObfuscatedOkHttp(
            ClassLoader cl,
            String packageName,
            long versionCode,
            long apkMtime,
            String[] apkPaths) {
        String wire = null;
        boolean canCache = packageName != null && !packageName.isEmpty();
        if (canCache) {
            try {
                wire = NativeBridge.nativeQueryDexCache(packageName, versionCode, apkMtime);
            } catch (Throwable ignored) {
            }
        }

        if (wire == null) {
            try {
                String scanned = NativeBridge.nativeScanApks(apkPaths, DEX_SCAN_TIMEOUT_MS);
                if (scanned == null) return 0;
                boolean timedOut = false;
                if (scanned.startsWith("TIMEOUT\n")) {
                    timedOut = true;
                    wire = scanned.substring("TIMEOUT\n".length());
                } else if ("TIMEOUT".equals(scanned)) {
                    timedOut = true;
                    wire = "";
                } else {
                    wire = scanned;
                }
                if (canCache && !timedOut) {
                    NativeBridge.nativeStoreDexCache(packageName, versionCode, apkMtime, wire);
                }
            } catch (Throwable ignored) {
                return 0;
            }
        }

        if (wire == null || wire.isEmpty()) return 0;

        int hooked = 0;
        String[] lines = wire.split("\n");
        for (String line : lines) {
            if (line == null || line.isEmpty()) continue;
            String[] parts = line.split("\\|");
            if (parts.length != 4) continue;
            String clsName = parts[0];
            String methodName = parts[1];
            String param1Desc = parts[3];
            try {
                Class<?> cls = Class.forName(clsName, false, cl);
                for (Method m : cls.getDeclaredMethods()) {
                    if (!methodName.equals(m.getName())) continue;
                    Class<?>[] params = m.getParameterTypes();
                    if (params.length != 2 || params[0] != String.class) continue;
                    if (!descriptorMatches(params[1], param1Desc)) continue;
                    if (hookOkHttpCheckMethod(m, CertEvaluator.DETAIL_OKHTTP_OBFUSCATED)) {
                        hooked++;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return hooked;
    }

    private static boolean descriptorMatches(Class<?> cls, String dexDesc) {
        if (cls == null || dexDesc == null) return false;
        if (cls.isArray()) {
            return cls.getName().replace('.', '/').equals(dexDesc);
        }
        String expected = "L" + cls.getName().replace('.', '/') + ";";
        return expected.equals(dexDesc);
    }
}
