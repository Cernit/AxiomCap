# /// script
# requires-python = ">=3.9"
# dependencies = ["aiohttp>=3.11,<4", "grpcio-tools>=1.64,<2", "brotli>=1.1", "zstandard>=0.23"]
# ///
"""Run with uv run netlab/test_echo.py. No public or LAN traffic is needed."""

import contextlib
import io
import unittest
from unittest.mock import patch

from aiohttp.test_utils import TestClient, TestServer

import echo


class ListenerTests(unittest.TestCase):
    def test_default_includes_one_private_route_and_loopback(self):
        with patch("echo.socket.socket") as factory:
            route = factory.return_value.__enter__.return_value
            for address in ("192.168.1.8", "10.0.0.4", "172.16.0.42", "172.31.2.1"):
                route.getsockname.return_value = (address, 0)
                self.assertEqual(echo.listen_addresses([]), ["127.0.0.1", address])
            route.send.assert_not_called()
            route.sendto.assert_not_called()

    def test_unusable_route_keeps_loopback(self):
        with patch("echo.socket.socket") as factory:
            route = factory.return_value.__enter__.return_value
            for address in ("0.0.0.0", "127.0.0.1", "169.254.0.1", "203.0.113.1", "172.32.0.1"):
                route.getsockname.return_value = (address, 0)
                self.assertEqual(echo.listen_addresses([]), ["127.0.0.1"])
            route.connect.side_effect = OSError("offline")
            self.assertEqual(echo.listen_addresses([]), ["127.0.0.1"])

    def test_explicit_modes_ignore_default_route(self):
        with patch("echo.default_lan_address") as discover:
            self.assertEqual(echo.listen_addresses(["--local-only"]), ["127.0.0.1"])
            self.assertEqual(echo.listen_addresses(["--lan", "192.168.2.8"]), ["192.168.2.8"])
            discover.assert_not_called()

    def test_invalid_or_conflicting_options_fail_before_binding(self):
        for args in (["--lan", "0.0.0.0"], ["--lan", "203.0.113.1"], ["--lan", "localhost"],
                     ["--lan", "192.168.1.8:8765"], ["--local-only", "--lan", "10.0.0.2"]):
            with self.subTest(args=args), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as error:
                echo.listen_addresses(args)
            self.assertEqual(error.exception.code, 2)


class HealthTests(unittest.IsolatedAsyncioTestCase):
    async def test_lan_mode_health_does_not_reflect_client_headers(self):
        app = echo.application(local=False)
        self.assertNotIn(echo.local_services, app.cleanup_ctx)
        async with TestClient(TestServer(app, host="127.0.0.1")) as client:
            response = await client.get("/health", headers={"X-Example": "not echoed"})
            self.assertEqual(response.status, 200)
            self.assertEqual(response.headers["Cache-Control"], "no-store")
            self.assertEqual(await response.json(), {"service": "NetLab", "ok": True})


if __name__ == "__main__":
    unittest.main()
