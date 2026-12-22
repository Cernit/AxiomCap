# NetLab Pinning Test Fixtures (Public Non-Sensitive Test Data)

These certificates and private key are **public, non-sensitive local test fixtures**
used solely by `tools/pin_origin.py` and `netlab` to exercise real TLS SPKI pinning
(`NetworkSecurityConfig <pin-set>`, custom `X509TrustManager`, `OkHttp CertificatePinner`,
custom `HostnameVerifier`, and `OkHttp Interceptor`) in offline 4-state acceptance tests.

- `pin_root.pem` (copied to `netlab/src/main/res/raw/netlab_pin_root.pem`)
  - Subject: `CN=NetLab Pin Test Root CA`
  - SPKI SHA-256: `sha256/iI8Uk8hkfhVX7+8UdgCUkdLMIppiTnO7tyw0O1vUq90=`
- `pin_server.pem` + `pin_server.key`
  - SAN: `DNS:pin.netlab.test`, `IP:10.0.2.2`, `IP:127.0.0.1`
  - SPKI SHA-256: `sha256/RlyxzhkE2utulq8oH22o4drFsK/jI/PUnaCe9wGNHNE=`

Never use these test fixtures in production.
