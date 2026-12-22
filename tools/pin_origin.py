#!/usr/bin/env python3
"""Deterministic local HTTPS origin for NetLab real SSL Pinning 4-state acceptance tests.

Serves HTTPS using the public non-sensitive test fixture certificates under
tools/fixtures/netlab_pin/ (SAN: pin.netlab.test, 10.0.2.2, 127.0.0.1).
"""
import argparse
import http.server
import json
import os
import ssl

FIXTURE_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures", "netlab_pin")


class PinOriginHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = json.dumps({
            "ok": True,
            "origin": "pin.netlab.test",
            "path": self.path,
            "host": self.headers.get("Host", ""),
            "netlab_id": self.headers.get("X-NetLab-Id", ""),
        }).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        print(f"[pin_origin] {self.address_string()} - {fmt % args}")


def main():
    parser = argparse.ArgumentParser(description="NetLab deterministic HTTPS pinning test origin")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8766)
    args = parser.parse_args()

    cert_file = os.path.join(FIXTURE_DIR, "pin_server.pem")
    key_file = os.path.join(FIXTURE_DIR, "pin_server.key")

    server = http.server.ThreadingHTTPServer((args.host, args.port), PinOriginHandler)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(certfile=cert_file, keyfile=key_file)
    server.socket = ctx.wrap_socket(server.socket, server_side=True)
    print(f"[pin_origin] listening on https://{args.host}:{args.port} (CN=pin.netlab.test)")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
