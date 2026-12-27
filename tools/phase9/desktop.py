"""Exercise the real browser UI and Codex MCP client against the isolated phone."""

import argparse
import json
import os
import platform
import subprocess
import sys
import tempfile
import time
from contextlib import ExitStack, contextmanager
from pathlib import Path

from playwright.sync_api import expect, sync_playwright

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "phase8"))
from verify_tools import BUILD, Device, choose_session, compare_code, web_url

BINARY = BUILD / ("axiomcap-mcp.exe" if os.name == "nt" else "axiomcap-mcp")


@contextmanager
def codex(examples=None):
    # A disposable MCP client. No user config, model turns, or stored credentials.
    with tempfile.TemporaryDirectory() as tmp:
        home = Path(tmp).resolve()
        config = (
            "[mcp_servers.axiomcap-mcp]\ncommand = "
            + json.dumps(str(BINARY))
            + "\nargs = "
            + json.dumps(["serve"])
            + "\nenv = { AXIOMCAP_MCP_HOME = " + json.dumps(os.environ["AXIOMCAP_MCP_HOME"]) + " }"
            + "\n"
        )
        (home / "config.toml").write_text(config)
        env = {key: os.environ[key] for key in ("PATH", "SYSTEMROOT", "TEMP", "TMP") if key in os.environ}
        env.update(HOME=os.environ.get("HOME", str(home)), CODEX_HOME=str(home))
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
                    "mcpServer/tool/call", threadId=thread, server="axiomcap-mcp", tool=tool, arguments=args or {}
                )
                if error:
                    assert reply.get("isError") and reply["content"][0]["text"] == error, (tool, error)
                    return
                assert not reply.get("isError"), (tool, reply["content"][0]["text"])
                if examples is not None:
                    examples.append({"operation": tool, "request": args or {}, "response": reply["structuredContent"]})
                return reply["structuredContent"]

            yield call
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=4)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def check_workspace(page, shop, record):
    """Exercise the inspector and navigation on the same six imported rows."""
    rows = page.locator("#rows tr")
    expect(rows).to_have_count(6)
    expect(page.locator("#insights .latency button")).to_have_count(6)
    assert page.locator("#rows").bounding_box()["y"] < page.viewport_size["height"]
    page.click("#theme")
    page.click('#themes [data-theme="dark"]')
    page.reload()
    expect(page.locator("html")).to_have_attribute("data-theme", "dark")
    expect(rows).to_have_count(6)
    page.click("#theme")
    page.click('#themes [data-theme="auto"]')
    page.keyboard.press("/")
    expect(page.locator("#keyword")).to_be_focused()
    page.locator("#keyword").fill("/v2/items")
    page.keyboard.press("Enter")
    expect(rows).to_have_count(4)
    page.click('[data-category="failures"]')
    expect(rows).to_have_count(1)
    page.click("#tickPage")
    page.click("#showFilters")
    page.fill("#methods", "POST")
    page.click("#addScope")
    page.keyboard.press("Escape")
    expect(page.locator("#methods")).to_have_value("")
    expect(page.locator("#scopeRules > div")).to_have_count(0)
    expect(page.locator("#selectionCount")).to_contain_text("1")
    page.click("#historyNav")
    page.fill("#historySearch", shop[:10])
    page.select_option("#historyType", "closedHistory")
    page.click("#historyList button")
    expect(rows).to_have_count(6)
    expect(page.locator("#keyword")).to_have_value("")
    expect(page.locator("#source")).to_have_value("closedHistory")
    expect(page.locator("#tickPage")).not_to_be_checked()
    page.click("#showFilters")
    page.fill("#term", "try again")
    page.select_option("#textScope", "responseBody")
    page.click("#apply")
    expect(rows).to_have_count(1)
    page.click("#insights .latency button")
    expect(page.locator("#fields")).to_contain_text(record)
    page.click('[data-detail="response"]')
    expect(page.locator("#messageRows")).to_contain_text("try again")
    page.keyboard.press("Escape")
    page.click("#related")
    page.locator("#report .examples", has_text="后续同目标请求").get_by_text("对比").click()
    page.select_option("#part", "body")
    expect(page.locator("#messageStatus")).to_contain_text("耗时减少 656 ms")
    expect(page.locator("#messageRows .changed")).to_have_count(5)
    desktop = page.viewport_size
    for width in [320, 390, 820, 1024, 1440]:
        page.set_viewport_size({"width": width, "height": 740})
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), width
        assert page.locator("#messageView").evaluate("el => el.scrollWidth <= el.clientWidth + 1"), width
    page.set_viewport_size(desktop)
    page.click("#swap")
    expect(page.locator("#messageStatus")).to_contain_text("耗时增加 656 ms")
    page.click("#closeMessage")
    page.click("#trafficNav")
    page.click("#closeDetail")
    expect(rows).to_have_count(1)
    page.click("#filterChips .link")
    expect(rows).to_have_count(6)
    page.keyboard.press("ArrowDown")
    expect(rows.first).to_have_class("selected")
    page.keyboard.press("ArrowDown")
    expect(rows.nth(1)).to_have_class("selected")
    expect(page.locator("#fields")).to_contain_text(rows.nth(1).locator("button").get_attribute("title"))
    page.keyboard.press("Escape")
    expect(page.locator("#inspector")).to_be_hidden()
    page.click("#waterfall")
    expect(page.locator("#rows .record-id line")).to_have_count(6)
    expect(page.locator("#timeScale")).to_contain_text("2004 ms")
    for i in (3, 2):
        rows.nth(i).locator("input").check()
    page.click("#batchCompare")
    page.select_option("#part", "body")
    expect(page.locator("#messageStatus")).to_contain_text("耗时减少 656 ms")
    expect(page.locator("#messageSides > div").first).to_contain_text(record)
    page.keyboard.press("Escape")
    page.click("#unselect")
    expect(page.locator("#batchCompare")).to_be_hidden()
    page.set_viewport_size({"width": 390, "height": 740})
    rows.nth(3).locator(".record-id button").click()
    page.click("#related")
    expect(page.locator("#analysis")).to_be_visible()
    expect(page.locator("#inspector")).to_be_hidden()
    page.click("#trafficNav")
    expect(page.locator("#fields")).to_contain_text(record)
    page.click("#closeDetail")
    page.click("#waterfall")
    page.set_viewport_size(desktop)
    print("theme, search, filters, history, waterfall, comparisons, narrow layout and keyboard passed", flush=True)


def check_live(device):
    """Verify Codex sees saved settings and a complete loopback response before capture stops."""
    with tempfile.TemporaryDirectory() as profile:
        os.environ["AXIOMCAP_MCP_HOME"] = profile
        examples = []
        with codex(examples) as call, device.start("live") as ready:
            compare_code([str(BINARY)], ready, lambda code: device.command("approve", code=code))
            caps = call("capabilities")
            assert "liveHistory" in caps["sources"] and "records_body" in caps["operations"]
            assert {"display", "observer", "guard", "standby"} <= set(caps["configDomains"])
            active = call("capture_status")
            assert active["running"] and not active["capturePaused"] and active["sessionId"] == ready["sessionId"]
            source = {"sessionId": ready["sessionId"], "source": "liveHistory"}
            page = call("records_list", {**source, "includeContext": True})
            (row,) = page["items"]
            assert row["context"]["path"] == "/observed" and row["durationMs"] == 54
            version = page["version"]
            sample = {"source": "liveHistory", "ref": row["ref"], "version": version}
            detail = call("records_get", {**sample, "includeContext": True})
            assert detail["hasResponse"] and detail["context"]["path"] == "/observed"
            assert call("records_explore", sample)["path"] == "/observed"
            body = {**sample, "direction": "response", "encoding": "utf8", "limit": 2}
            left = call("records_body", body)
            right = call("records_body", {**body, "offset": left["nextOffset"]})
            assert left["data"] + right["data"] == "pong" and "nextOffset" not in right
            assert not right["partial"] and not right["incomplete"]
            assert call("records_analyze", {**source, "version": version})["report"]["http"] == 1
            assert call("session_get", {**source, "version": version})["snapshotMs"] == page["snapshotMs"]
            for op in ("records_messages", "records_checks", "records_tags", "records_fields"):
                report = call(op, {**source, "version": version})
                assert report["version"] == version and report["scanComplete"] and report["total"] == 1
            for op in ("plugins_list", "guard_events"):
                assert "items" in call(op)
            for domain in caps["configDomains"]:
                assert "savedRevision" in call("config_get", {"domain": domain})
            display = {"domain": "display"}
            original = call("config_get", display)["config"]["compactRows"]
            for value in (not original, original):
                base = call("config_get", display)["savedRevision"]
                preview = call("config_preview", {**display, "expectedRevision": base, "patch": {"compactRows": value}})
                confirm = {"expectedRevision": base, "confirmationId": preview["change"]["confirmationId"]}
                call("config_apply", confirm)
                until = time.monotonic() + 5
                while True:
                    saved = call("config_get", display)
                    if saved["change"]["state"] not in {"pending", "saving"}:
                        break
                    assert time.monotonic() < until, "Configuration did not finish"
                    time.sleep(0.1)
                assert saved["change"]["state"] == "saved" and saved["config"]["compactRows"] is value
            after = call("capture_status")
            assert after["running"] and not after["capturePaused"] and after["sessionId"] == ready["sessionId"]
            (BUILD / "live-snapshot.json").write_text(json.dumps(examples, ensure_ascii=False), encoding="utf-8")
            print("Codex + Android liveHistory, body paging, exploration, analysis and settings passed", flush=True)


def check(device, browser, transport):
    with ExitStack() as clients:
        with device.start(transport) as ready:
            os.environ["AXIOMCAP_MCP_HOME"] = str(BUILD / "profile")
            cmd = [str(BINARY)]
            call = clients.enter_context(codex())
            page = browser.new_page()
            clients.callback(page.close)
            page.set_default_timeout(12000)
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            for attempt in range(2):
                compare_code(cmd, ready, lambda code: device.command("approve", code=code))
                page.goto(web_url(clients, cmd))
                expect(page.locator("#rows tr").first).to_be_visible()
                page.reload()
                expect(page.locator("#rows tr").first).to_be_visible()
                assert [s["sessionId"] for s in call("sessions_list")["items"]] == [ready["shop"]]
                if not attempt:
                    check_workspace(page, ready["shop"], ready["record"])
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
                with page.expect_response("**/v1/records_get") as web:
                    page.locator("#rows button").click()
                assert web.value.json() == detail
                expect(page.locator("#fields")).to_contain_text(ready["record"])
                if not attempt:
                    device.command("revoke")
                    call("records_get", query, error="unauthorized")
                    page.click("#query")
                    expect(page.locator("#workspace")).to_be_hidden()
                    expect(page.locator("#fields")).to_be_empty()
        call("records_get", query, error="device_unavailable")
        if page.locator("#workspace").is_visible():
            page.click("#query")
        expect(page.locator("#workspace")).to_be_hidden()
        expect(page.locator("#fields")).to_be_empty()
        assert not errors, errors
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
    parser.add_argument("--live-only", action="store_true", help="Only run the local synthetic capture and Codex checks")
    options = parser.parse_args()
    check_live(Device(options.serial))
    if options.live_only:
        raise SystemExit(0)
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
