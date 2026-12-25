"""Exercise the real browser UI and Codex MCP client against the isolated phone."""

import argparse
import json
import os
import platform
import re
import subprocess
import sys
import tempfile
from contextlib import ExitStack, contextmanager
from pathlib import Path

from playwright.sync_api import expect, sync_playwright

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "phase8"))
from verify_tools import BUILD, Device, choose_session

BINARY = BUILD / ("axiom-mcp.exe" if os.name == "nt" else "axiom-mcp")


@contextmanager
def codex(args):
    # A disposable MCP client. No user config, model turns, or stored credentials.
    with tempfile.TemporaryDirectory() as tmp:
        home = Path(tmp).resolve()
        config = (
            "[mcp_servers.axiom]\ncommand = "
            + json.dumps(str(BINARY))
            + "\nargs = "
            + json.dumps(args)
            + "\n"
        )
        (home / "config.toml").write_text(config)
        env = {key: os.environ[key] for key in ("PATH", "SYSTEMROOT", "TEMP", "TMP") if key in os.environ}
        env.update(HOME=str(home), CODEX_HOME=str(home))
        proc = subprocess.Popen(
            ["codex", "app-server", "--stdio"],
            cwd=home,
            env=env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
        )
        seq = 0

        def request(method, **params):
            nonlocal seq
            seq += 1
            proc.stdin.write(json.dumps({"method": method, "id": seq, "params": params}) + "\n")
            proc.stdin.flush()
            for line in proc.stdout:
                msg = json.loads(line)
                if msg.get("id") == seq:
                    if "error" in msg:
                        raise RuntimeError(method, msg["error"])
                    return msg["result"]
            raise RuntimeError("Codex exited")

        try:
            request(
                "initialize",
                clientInfo={"name": "axiom_smoke", "version": "1"},
                capabilities={"experimentalApi": True, "requestAttestation": False},
            )
            proc.stdin.write('{"method":"initialized"}\n')
            thread = request("thread/start", ephemeral=True, cwd=str(home))["thread"]["id"]

            def call(tool, args=None, error=None):
                reply = request(
                    "mcpServer/tool/call", threadId=thread, server="axiom", tool=tool, arguments=args or {}
                )
                if error:
                    assert reply.get("isError") and reply["content"][0]["text"] == error, (tool, error)
                    return
                assert not reply.get("isError"), (tool, reply["content"][0]["text"])
                return reply["structuredContent"]

            yield call
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def check(device, browser, transport):
    with ExitStack() as clients:
        with device.start(transport) as ready:
            port = str(ready["port"])
            if transport == "lan":
                args = ["-lan", ready["lan"].split("/")[0] + ":" + port, "-pin", ready["pin"]]
                helper = clients.enter_context(
                    subprocess.Popen([BINARY, *args, "-web"], stderr=subprocess.PIPE, text=True)
                )
                clients.callback(helper.terminate)
                url = re.search(r"http://127\.0\.0\.1:\d+/", helper.stderr.readline()).group()
            else:
                args = ["-port", port]
                url = "http://127.0.0.1:" + port + "/"
            call = clients.enter_context(codex(args))
            page = browser.new_page()
            clients.callback(page.close)
            page.set_default_timeout(12000)
            page.goto(url)
            for attempt in range(2):
                page.click("#pair")
                expect(page.locator("#code")).to_be_visible()
                device.command("approve", role="web", code=page.inner_text("#code"))
                device.command("approve", role="mcp", code=call("pair")["code"])
                assert [s["sessionId"] for s in call("sessions_list")["items"]] == [ready["shop"]]
                choose_session(page, ready["shop"], "closedHistory")
                page.fill("#upstream", "503")
                with page.expect_response("**/v1/records_list") as web:
                    page.click("#query")
                listing = call(
                    "records_list",
                    {"sessionId": ready["shop"], "source": "closedHistory", "filter": {"upstreamCode": 503}},
                )
                (row,) = listing["items"]
                assert web.value.json()["items"] == [row]
                assert row["ref"]["recordId"] == ready["record"] and row["ref"]["sessionId"] == ready["shop"]
                assert (row["method"], row["upstreamCode"], row["durationMs"]) == ("GET", 503, 910)
                query = {"ref": row["ref"], "version": listing["version"], "source": "closedHistory"}
                detail = call("records_get", query)
                if not attempt:
                    device.command("revoke", role="mcp")
                    call("records_get", query, error="unauthorized")
                with page.expect_response("**/v1/records_get") as web:
                    page.locator("#rows button").click()
                assert web.value.json() == detail
                expect(page.locator("#fields")).to_contain_text(ready["record"])
                if not attempt:
                    device.command("revoke", role="web")
                    page.click("#query")
                    expect(page.locator("#workspace")).to_be_hidden()
                    expect(page.locator("#fields")).to_be_empty()
        call("records_get", query, error="device_unavailable")
        if page.locator("#workspace").is_visible():
            page.click("#query")
        expect(page.locator("#workspace")).to_be_hidden()
        expect(page.locator("#fields")).to_be_empty()
        print(
            transport,
            "GET 503 / 910 ms, full reference, revocation, re-pairing and disconnect passed",
            flush=True,
        )


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Do not disable assertions")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--browser")
    parser.add_argument("--lan", action="store_true", help="Also open LAN HTTPS on a trusted Wi-Fi network")
    options = parser.parse_args()
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=options.browser)
        try:
            print(
                platform.platform(),
                browser.version,
                subprocess.check_output(["codex", "--version"], text=True).strip(),
            )
            check(Device(options.serial), browser, "adb")
            if options.lan:
                check(Device(options.serial), browser, "lan")
        finally:
            browser.close()
