# SSL Unpinning (Certificate Chain Replay): Guide & Architecture

[Home](../README.md) · [中文](ssl-unpinning_CN.md) · [Docs Index](README.md) · [HTTPS Inspection](getting-started.md#https-inspection-and-pinning-bypass) · [Zygisk Module Source](../zygisk/)

On Android 7 and above, apps do not trust user-installed CA certificates by default. Even after installing a capture CA into the system trust store, apps that enforce **SSL Pinning** or Certificate Transparency (CT) checks will still reject MITM certificates.

AxiomCap solves this with a **coordinated proxy + Zygisk "Certificate Chain Replay"** architecture that handles most Java and native pinning implementations with minimal native footprint and tight security boundaries—while keeping breakpoints, rewrites, scripts, local mock, and HTTP/3 working seamlessly.

---

## Why Certificate Chain Replay Instead of Traditional Hooking?

Traditional Frida / Xposed modules cannot coordinate with the MITM proxy. Instead, they search app code for classes such as `CertificatePinner`, `TrustManager`, `HostnameVerifier`, or `Cronet` and forcibly override their return values. This brings three inherent drawbacks:

1. **Fragile under obfuscation**: Class obfuscation, DEX packing, OkHttp `Interceptor` checks, or custom verifiers reading `SSLSession.getPeerCertificates()` break class-based hooks immediately.
2. **Heavy runtime dependencies & large surface area**: Relying on LSPlant / Frida / Xposed couples tightly to private ART internals and creates constant maintenance churn across Android releases.
3. **Weakened security boundaries**: Blindly returning "valid" defeats canary-pin probes (which intentionally test an invalid cert to detect tampering) and can weaken verification on unrelated connections.

**AxiomCap tackles the root cause**: almost every SSL Pinning failure happens because the target process sees `[MITM_Leaf, AxiomCapCa]` at the TLS layer instead of the real upstream server's `[Real_Leaf, Real_Intermediate, ...]`.

```text
Target App TLS Verification Exit               AxiomCap MITM Proxy (engine/)
       │                                                  │
       │  1. Initiates TLS / QUIC handshake               │  2. Proxy mirrors app ClientHello (uTLS)
       ├─────────────────────────────────────────────────►│     Single-connection preconnect fetches real
       │                                                  │     cert chain + SCT + OCSP from upstream
       │                                                  │
       │  3. Issues MITM leaf + session HMAC auth         │
       │◄─────────────────────────────────────────────────┤     Delivers session-MAC-authenticated real
       │                                                  │     upstream bundle (cert extension or zero-OID SHM)
       ▼
Lightweight Zygisk Module (zygisk/)
  · Verifies local active capture-session MAC (invalidated immediately on stop/rotation)
  · Replays the real upstream chain + SCT + OCSP at Conscrypt JNI / OpenSSL·BoringSSL PLT / SSL_SESSION exits
  · In ca_bound mode, runs the app's own TrustManager / verify callbacks normally—never force-accepts invalid certs
```

---

## Key Capabilities

- **Zero heavy hooking frameworks**: No Frida, Xposed, or LSPlant, and no private ART internals—just a compact native C++ module with a lightweight ELF scanner.
- **Default `ca_bound` security mode**: Replays the upstream chain only when the peer certificate carries an HMAC authenticated by the local active capture session, and **defers to the app's own verification result against the real upstream chain** (naturally resisting canary pins). Stopping capture or switching to direct connections restores unmodified behavior. A fallback **Permissive mode (during capture only)** is available when needed.
- **Full-stack TLS coverage**:
  - **Java / Conscrypt**: Covers `X509TrustManager`, `X509TrustManagerExtensions`, OkHttp `CertificatePinner` / `Interceptor`, Retrofit / Ktor / Apollo, and custom `HostnameVerifier`; uses a minimal-footprint path on dynamic Conscrypt (no Priority-1 Provider injection).
  - **Native OpenSSL / BoringSSL**: Consistent replay across PLT exits and `SSL_SESSION` mappings while keeping original verify callbacks executing normally—covering `libcurl`, C++ SDKs, and post-handshake native checks.
  - **Cronet / WebView**: Handles pinning and CT rejections triggered via `X509Util.isKnownRoot` after system CA mounting.
  - **HTTP/3 (QUIC)**: Supports QUIC handshakes and Cronet QUIC TrustManager coordinated replay.
  - **Flutter / static BoringSSL**: Built-in ARM64 static TLS symbol/pattern scanning.
  - **No-SNI / plain-IP TLS**: Supports decryption and `ca_bound` verification for IP-literal targets and handshakes without SNI.
- **Low footprint & low latency**: The proxy supports **uTLS mirroring of the app's original ClientHello fingerprint** and **single-connection preconnect** (avoiding a separate probe handshake to cut first-connect latency); supports passing upstream certificate bundles over shared memory (SHM) to avoid custom certificate OIDs; uses SHM for live hot-sync of settings.
- **Safety & stability**:
  - **System CA and bypass modules are decoupled**: For regular HTTPS without pinning, install only `axiomcap-ca.zip` (pure shell mount, **no Zygisk needed**). Install `axiomcap-unpin.zip` only when SSL Pinning is present.
  - **Zero-residue unload for unselected apps**: Processes outside the target scope unload the module immediately; the compiled `.so` ships without `PT_TLS` or user global destructors for safe `DLCLOSE` teardown.
  - **Strict 3-app limit**: Pinning bypass targets at most **3 explicitly selected apps** at a time. Exceeding 3 apps—or selecting All apps / Exclude mode—keeps bypass inactive (enforced in both the app and the Zygisk companion) to prevent system-wide injection overhead or unintended impact on launchers and protected apps.
  - **Automatic crash circuit breaker**: If a target app crashes repeatedly during initialization, the breaker trips for that app to prevent crash loops; inspect the reason and reset in one tap inside settings.

---

## Quick Setup

### Prerequisites

- Root access (**Magisk**, **KernelSU**, or **APatch**).
- **Zygisk** enabled (built-in Zygisk, **ZygiskNext**, or **ReZygisk**).
- Use only on test devices and apps you are authorized to debug.

### Step 1: Install the System CA Module (`axiomcap-ca.zip`)

1. In AxiomCap, open **Capture → HTTPS inspection**, tap **Export system CA module**, and save `axiomcap-ca.zip`.
2. Flash the ZIP in Magisk / KernelSU / APatch and reboot.
3. Return to **Capture → HTTPS inspection** and verify the certificate status shows ready.

> If your target app does not enforce certificate pinning, you can already decrypt HTTPS after Step 1—no need to install the bypass module below.

### Step 2: Install the Pinning Bypass Module (`axiomcap-unpin.zip`)

1. Open **Capture → Pinning bypass** and export `axiomcap-unpin.zip`.
2. Flash the ZIP in Magisk / KernelSU / APatch and reboot.
3. Return to **Capture → Pinning bypass** and confirm the status shows **Module ready**.

### Step 3: Enable Bypass and Choose Scope

1. Turn on **Certificate pinning bypass** (off by default).
2. **Scope**: Keeping **Follow current targets** is recommended (or switch to a custom app list). Pinning bypass supports at most **3 specified apps**; if your capture target is All apps or exceeds 3 apps, switch to custom selection and pick up to 3 apps, otherwise bypass will not take effect.
3. **Policy mode**: Keep the default **Local capture CA only (`ca_bound`)**; switch to **Permissive mode** only for special compatibility debugging.
4. If the target app was already running before you toggled bypass or changed settings, AxiomCap displays a **Restart target app** button—tap it to cold-start the app with the latest configuration.
5. Return to **Capture**, pick **Root proxy** (VPN-free) or **Local VPN**, ensure **HTTPS inspection** is enabled, and tap **Start capture**.

---

## Troubleshooting & Maintenance

| Issue | What to Do |
| --- | --- |
| Status shows Zygisk not detected | Enable Zygisk in your root manager, or install ZygiskNext / ReZygisk and reboot. |
| Certificate verification still fails after enabling | Make sure the target app was **restarted** after enabling bypass; verify **HTTPS inspection** isn't set to passthrough-all and the host isn't in the passthrough list; inspect TLS errors under **Analysis → Analysis tools → Capture diagnostics**. |
| App tripped the circuit breaker | Check the breaker reason under **Pinning bypass** (e.g., static TLS scan or app-layer initialization issue), isolate layers in advanced options if needed, and tap Reset breaker. |
| Older module version warning after upgrading AxiomCap | Re-export the latest `axiomcap-unpin.zip`, flash it over the existing module, and reboot once. |

---

## Scope Boundaries & Non-Goals

To keep the architecture clean and maintainable, this module draws clear boundaries:

- **No adversarial anti-detection**: Does not attempt to defeat dedicated RASP checks, `/proc/self/maps` scans, GOT/PLT or `.text` integrity verification, or multi-signal anti-tamper systems. Kernel/mount hiding belongs to external tools (such as Shamiko / SUSFS), outside AxiomCap's scope.
- **Static private TLS stacks**: Go `crypto/tls`, Rust `rustls`, and heavily stripped custom BoringSSL internal callbacks are not generally auto-covered yet.
- **Fully open and auditable**: Complete source code is available in [`zygisk/`](../zygisk/), [`engine/upstream_cert.go`](../engine/upstream_cert.go), and [`engine/upstream_hello.go`](../engine/upstream_hello.go).
