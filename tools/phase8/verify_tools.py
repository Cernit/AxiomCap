"""Run the shipped phone, Web UI and MCP client against identical offline inputs."""

import argparse
import base64
import json
import pathlib
import secrets
import subprocess
import sys
import time
from contextlib import ExitStack, contextmanager

from playwright.sync_api import expect, sync_playwright

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools/phase7"))
from run import MCP  # Same stdio transport exercised by the device stress tests.

BUILD = ROOT / "build/phase8"
APP = "dev.axiomcap.phase8"
FIXTURE = json.loads((ROOT / "tools/fixtures/core/analysis-tools.json").read_text())
OPS = {
    "bytes_transform", "bytes_smart_decode", "protobuf_types", "records_protobuf",
    "rules_preview", "scripts_check", "scripts_test", "plugin_actions",
    "plugin_tool", "plugin_transform", "plugin_inspect", "plugin_session",
}


class Device:
    def __init__(self, serial):
        self.adb = ["adb", "-s", serial] if serial else ["adb"]
        self.seq = 0
        self.run = secrets.token_hex(12)

    def call(self, *args, check=False, **kwargs):
        return subprocess.run([*self.adb, *args], text=True, capture_output=True, timeout=15, check=check, **kwargs)

    def read(self, name):
        end = time.monotonic() + 25
        while time.monotonic() < end and self.proc.poll() is None:
            result = self.call("exec-out", "run-as", APP, "cat", "cache/phase8/" + name)
            if result.stdout.startswith("{"):
                data = json.loads(result.stdout)
                if name != "ready" or data["run"] == self.run:
                    return data
            time.sleep(0.15)
        raise RuntimeError(f"Device did not publish {name}")

    def command(self, op, **kwargs):
        self.seq += 1
        body = json.dumps(dict(run=self.run, seq=self.seq, op=op, **kwargs))
        self.call("shell", "-T", "run-as", APP, "sh", "-c",
                  "'cd cache/phase8 && cat > input && mv input command'", input=body, check=True)
        if op != "stop":
            return self.read(f"reply-{self.seq}")

    @contextmanager
    def start(self, desktop=None):
        self.call("get-state", check=True)
        cmd = ["shell", "am", "instrument", "-w", "-e", "run", self.run, "-e", "class",
               "dev.axiomcap.AnalysisDeviceTest", APP + ".test/androidx.test.runner.AndroidJUnitRunner"]
        if desktop:
            cmd[-1:-1] = ["-e", "desktop", desktop]
        with (BUILD / "instrument.log").open("w") as log:
            self.proc = subprocess.Popen([*self.adb, *cmd], stdout=log, stderr=log)
            try:
                ready = self.read("ready")
                if desktop == "lan":
                    yield ready
                    return
                tcp = "tcp:" + str(ready["port"])
                self.call("forward", "--no-rebind", tcp, tcp, check=True)
                try:
                    yield ready
                finally:
                    self.call("forward", "--remove", tcp, check=True)
            finally:
                if self.proc.poll() is None:
                    try:
                        self.command("stop")
                        self.proc.wait(timeout=12)
                    except (subprocess.SubprocessError, RuntimeError):
                        self.call("shell", "am", "force-stop", APP)
                        self.proc.wait(timeout=12)
                log.flush()
                if "OK (1 test)" not in (BUILD / "instrument.log").read_text():
                    raise RuntimeError("Device check failed. See build/phase8/instrument.log")


def denied(mcp, op, args, reason="forbidden"):
    result = mcp.rpc("tools/call", {"name": op, "arguments": args})
    assert result.get("isError") and result["content"][0]["text"] == reason, (op, result)


def choose_session(page, session, source="workingSet"):
    for key, value in [("session", session), ("source", source)]:
        control = page.locator("#" + key)
        if control.input_value() != value:
            with page.expect_response("**/v1/records_list"):
                control.select_option(value)
    expect(page.locator("#rows tr").first).to_be_visible()


def choose_record(page, record):
    with page.expect_response("**/v1/records_get"):
        page.locator('#rows button[title="' + record + '"]').click()
    expect(page.locator("#fields")).to_contain_text(record)


def invoke(page, op, trigger="#toolRun"):
    with page.expect_response("**/v1/" + op) as response:
        page.locator(trigger).click()
    assert response.value.ok, (op, response.value.status, response.value.text())
    expect(page.locator("#toolCancel")).to_be_hidden()
    return response.value.json()


def check_panel(page, name):
    panel = page.locator("#toolPanel")
    desktop = page.viewport_size
    for width, height, suffix in [(desktop["width"], desktop["height"], ""), (390, 844, "-narrow")]:
        page.set_viewport_size({"width": width, "height": height})
        panel.screenshot(path=BUILD / (name + suffix + ".png"))
        assert panel.evaluate("""el => el.scrollWidth <= el.clientWidth + 1 &&
                              el.getBoundingClientRect().right <= innerWidth + 1"""), (name, width)
    page.set_viewport_size(desktop)


def example(op, args, result):
    # Collect only synthetic fixture traffic; no pair codes, headers or tokens.
    assert op in OPS
    EXAMPLES.setdefault(op, {"operation": op, "request": args, "response": result})


EXAMPLES = {}


def mcp_call(mcp, op, args):
    result = mcp.call(op, args)
    example(op, args, result)
    return result


def byte_checks(page, mcp):
    for op, key, expected in [("bytes_transform", "transform", "transformed"),
                              ("bytes_smart_decode", "smart", "decoded")]:
        args = FIXTURE[key]
        page.select_option("#toolKind", op)
        page.select_option("#byteFormat", "base64")
        page.fill("#byteData", args["data"])
        if key == "transform":
            page.select_option("#byteAction", args["action"])
        assert invoke(page, op) == mcp_call(mcp, op, args) == FIXTURE[expected]
    expect(page.locator("#toolOutput")).to_contain_text("Hi!")
    check_panel(page, "bytes")
    page.locator("#toolOutput button").last.click()
    assert page.input_value("#byteData") == "SGkh"
    page.fill("#byteData", "%%%")
    page.click("#toolRun")
    expect(page.locator("#toolStatus")).to_contain_text("Base64")
    data = base64.b64encode(b"x" * (256 * 1024)).decode()
    assert "notice" in mcp.call("bytes_transform", {"action": "hex.encode", "data": data})
    assert mcp.call("bytes_transform", {"action": "url.decode", "data": data})["steps"][0]["data"] == data
    print("byte transforms, smart steps and limits passed", flush=True)


def sample(mcp, session, source="workingSet", **filters):
    listing = mcp.call("records_list", {"source": source, "sessionId": session, "filter": filters})
    assert listing["scanComplete"] and len(listing["items"]) == 1, session
    return {"ref": listing["items"][0]["ref"], "version": listing["version"], "source": source}


def proto_checks(page, mcp, rpc):
    expected = FIXTURE["proto"]
    choose_session(page, rpc, "closedHistory")
    lookup = sample(mcp, rpc, "closedHistory")
    choose_record(page, lookup["ref"]["recordId"])
    with page.expect_response("**/v1/protobuf_types") as result:
        page.click("#toolSample")
    types = mcp_call(mcp, "protobuf_types", {})
    assert result.value.json() == types
    assert expected["type"] in types["items"]
    args = dict(**lookup, schemaVersion=types["version"], direction="request")
    original = invoke(page, "records_protobuf")
    assert original == mcp.call("records_protobuf", args)
    assert original["view"]["Method"] == expected["method"]
    assert original["view"]["Fields"][9]["Value"] == expected["request"]
    page.select_option("#protoType", expected["type"])
    page.select_option("#protoDirection", "response")
    for i, stock in enumerate(expected["response"]):
        args.update(direction="response", type=expected["type"], frame=i)
        decoded = invoke(page, "records_protobuf", "#toolRun" if not i else "#toolOutput button:nth-of-type(2)")
        assert decoded == mcp_call(mcp, "records_protobuf", args.copy())
        assert decoded["view"]["Fields"][9]["Value"] == stock
        assert decoded["view"]["Fields"][3]["Value"] == "72623859790382856"
        assert len(decoded["frames"]) == 3
        expect(page.locator("#toolOutput button").last).to_be_disabled()
    assert mcp.call("records_protobuf", {**args, "frame": 2})["unavailable"] == "not_protobuf"
    denied(mcp, "schema_list", {})
    check_panel(page, "protobuf")
    assert page.input_value("#protoFrame") == "1"
    page.select_option("#protoDirection", "request")
    assert not page.input_value("#protoFrame")
    assert invoke(page, "records_protobuf")["view"]["Fields"][9]["Value"] == expected["request"]
    page.fill("#protoFrame", "1")
    page.check("#protoActual")
    assert not page.input_value("#protoFrame")
    page.fill("#protoFrame", "1")
    print("automatic type, manual frames, trailer rejection and schema boundary passed", flush=True)


def draft_checks(page, mcp, session):
    choose_session(page, session)
    assert not page.input_value("#protoFrame")
    lookup = sample(mcp, session, upstreamCode=503)
    choose_record(page, lookup["ref"]["recordId"])
    page.select_option("#toolKind", "rules_preview")
    page.select_option("#draftStage", FIXTURE["rule"]["action"])
    for key in ("method", "host", "path", "code"):
        page.fill("#draft" + key.capitalize(), str(FIXTURE["rule"][key]))
    result = invoke(page, "rules_preview")
    assert result == mcp_call(mcp, "rules_preview", dict(**lookup, rule=FIXTURE["rule"]))
    assert result["result"] == "match"
    page.fill("#draftIP", "192.0.2.1")
    assert invoke(page, "rules_preview")["result"] == "miss"
    page.fill("#draftIP", "")
    page.fill("#draftApp", "test.app")
    assert invoke(page, "rules_preview")["result"] == "unknown"
    page.fill("#draftApp", "")
    page.select_option("#toolKind", "scripts_test")
    page.fill("#draftMethod", "")
    page.fill("#draftScript", FIXTURE["script"]["source"])
    args = {"script": FIXTURE["script"]}
    assert invoke(page, "scripts_check", "#toolCheck") == mcp_call(mcp, "scripts_check", args) == {"valid": True}
    web = invoke(page, "scripts_test")
    trial = mcp_call(mcp, "scripts_test", dict(**lookup, **args))
    web["preview"]["durationMs"] = trial["preview"]["durationMs"]
    assert web == trial
    assert web["preview"]["before"]["status"] == 503 and web["preview"]["after"]["status"] == 202
    assert web["preview"]["log"].strip() == FIXTURE["log"]
    assert mcp.call("records_get", lookup)["upstreamCode"] == 503
    check_panel(page, "script")
    page.fill("#draftScript", "if (")
    assert not invoke(page, "scripts_check", "#toolCheck")["valid"]
    for long_script in ("x" * 32769, "讲" * 10923):
        page.fill("#draftScript", long_script)
        page.click("#toolCheck")
        expect(page.locator("#toolStatus")).to_contain_text("32 KiB")
        assert page.input_value("#draftScript") == long_script
    page.fill("#draftScript", "for (;;) {}")
    assert "notice" in invoke(page, "scripts_test")
    print("rule, missing fields, syntax, preview, timeout and unchanged response passed", flush=True)


def select_action(page, name):
    option = page.locator("#toolAction option", has_text=name)
    expect(option).to_have_count(1)
    page.select_option("#toolAction", option.get_attribute("value"))


def plugin_checks(page, mcp, session, device):
    initial = mcp.call("capabilities")
    assert "plugin_tool" not in initial["operations"]
    assert not mcp.call("plugin_actions")["items"]
    local = device.command("install")
    with page.expect_response("**/v1/plugin_actions") as result:
        page.select_option("#toolKind", "plugin_actions")
    catalog = mcp_call(mcp, "plugin_actions", {})
    actions = {x["kind"]: x for x in catalog["items"]}
    web_actions = {x["kind"]: x for x in result.value.json()["items"]}
    assert actions.keys() == web_actions.keys()
    caps = mcp.call("capabilities")
    assert OPS <= set(caps["operations"])
    assert initial["tagRevision"] != caps["tagRevision"]
    assert caps["pluginRevision"] == catalog["version"] != initial["pluginRevision"]
    assert actions["tools"]["actionRef"] != web_actions["tools"]["actionRef"]
    denied(mcp, "plugin_tool", {"actionRef": web_actions["tools"]["actionRef"]}, "revision_conflict")
    select_action(page, "提取 JSON 字段")
    page.fill("#param-data", "x" * 4097)
    page.click("#toolRun")
    expect(page.locator("#toolStatus")).to_contain_text("4096 字节")
    for key, value in FIXTURE["params"].items():
        page.fill("#param-" + key, value)
    tool = mcp_call(mcp, "plugin_tool", {"actionRef": actions["tools"]["actionRef"], "params": FIXTURE["params"]})
    assert tool["sections"] == invoke(page, "plugin_tool")["sections"] == local["tool"]
    expect(page.locator("#toolOutput")).to_contain_text(FIXTURE["pluginText"])
    select_action(page, "按键排序")
    page.select_option("#byteFormat", "text")
    page.fill("#byteData", '{"b":1,"a":2}')
    codec = mcp_call(mcp, "plugin_transform", {"actionRef": actions["encoders"]["actionRef"], "data": "eyJiIjoxLCJhIjoyfQ=="})
    assert codec["data"] == invoke(page, "plugin_transform")["data"] == local["codec"]
    choose_record(page, local["cart"])
    lookup = sample(mcp, session, methods=["POST"])
    select_action(page, "业务响应详情")
    inspector = dict(actionRef=actions["inspectors"]["actionRef"], **lookup)
    view = mcp_call(mcp, "plugin_inspect", inspector)
    assert view["sections"] == invoke(page, "plugin_inspect")["sections"] == local["inspector"]
    assert view["sections"][0]["title"] == "业务异常"
    # A filtered list must not silently change the input of a session action.
    page.fill("#upstream", "503")
    with page.expect_response("**/v1/records_list"):
        page.click("#query")
    expect(page.locator("#rows tr")).to_have_count(1)
    for kind, title, key, control in [("analyzers", "域名耗时统计", "sections", "analyzer"),
                                      ("exporters", "导出会话报告", "text", "exporter")]:
        select_action(page, title)
        args = {"actionRef": actions[kind]["actionRef"], "instanceId": caps["instanceId"], "sessionId": session,
                    "source": "workingSet", "version": lookup["version"]}
        remote = mcp_call(mcp, "plugin_session", args)
        web = invoke(page, "plugin_session")
        assert remote[key] == web[key] == local[control]
        assert web["session"]["count"] == web["session"]["total"] == 6
    check_panel(page, "session")
    print("plugin discovery and all five Android/Web/MCP comparisons passed", flush=True)
    return caps, inspector


def revocation_checks(page, mcp, device, before, inspector):
    page.fill("#upstream", "")
    with page.expect_response("**/v1/records_list"):
        page.click("#query")
    page.click("#openExtensions")
    page.select_option("#extKind", "tags")
    with page.expect_response("**/v1/records_tags"):
        page.click("#extRun")
    expect(page.locator("#extOutput")).to_contain_text("业务异常")
    select_action(page, "业务响应详情")
    refs = {inspector["actionRef"]}
    for command, version, title in [("disable", "1.1.0", "业务响应详情"),
                                    ("update", "2.0.0", "更新后的业务详情"),
                                    ("rollback", "1.1.0", "业务响应详情")]:
        device.command(command)
        off = mcp.call("capabilities")
        assert off["pluginRevision"] != before["pluginRevision"] and off["tagRevision"] != before["tagRevision"]
        assert "plugin_inspect" not in off["operations"]
        denied(mcp, "plugin_inspect", inspector, "revision_conflict")
        if command == "disable":
            # First let the normal heartbeat detect the change, then test manual refresh.
            expect(page.locator("#extStatus")).to_contain_text("重新扫描", timeout=16000)
            expect(page.locator("#extOutput")).to_be_empty()
            expect(page.locator("#toolAction option", has_text=title)).to_have_count(0)
            expect(page.locator("#toolRun")).to_be_hidden()
        device.command("enable")
        before = mcp.call("capabilities")
        assert off["pluginRevision"] != before["pluginRevision"] and off["tagRevision"] != before["tagRevision"]
        actions = mcp.call("plugin_actions")["items"]
        fresh = next(x for x in actions if x["kind"] == "inspectors")
        assert fresh["version"] == version and fresh["title"] == title and fresh["actionRef"] not in refs
        for ref in refs:
            denied(mcp, "plugin_inspect", dict(inspector, actionRef=ref), "revision_conflict")
        refs.add(fresh["actionRef"])
        inspector = dict(inspector, actionRef=fresh["actionRef"])
        assert mcp.call("plugin_inspect", inspector)["sections"][0]["title"] == "业务异常"
        if command != "disable":
            page.click("#toolReload")
        expect(page.locator("#toolAction option", has_text=title)).to_have_count(1, timeout=16000)
        expect(page.locator("#toolRun")).to_be_hidden()
        select_action(page, title)
        expect(page.locator("#toolPermission")).to_contain_text(version)
        expect(page.locator("#toolRun")).to_be_visible()
    print("disable, update, rollback and previous activation rejection passed", flush=True)
    device.command("revoke", role="mcp")
    denied(mcp, "plugin_inspect", inspector, "unauthorized")
    # Revoking one client does not revoke the independently paired browser.
    page.select_option("#toolKind", "bytes_transform")
    page.select_option("#byteFormat", "base64")
    page.select_option("#byteAction", FIXTURE["transform"]["action"])
    page.fill("#byteData", FIXTURE["transform"]["data"])
    assert invoke(page, "bytes_transform") == FIXTURE["transformed"]
    device.command("revoke", role="web")
    page.click("#toolRun")
    expect(page.locator("#workspace")).to_be_hidden()
    expect(page.locator("#toolOutput")).to_be_empty()
    assert not page.input_value("#draftScript") and not page.input_value("#byteData")
    page.click("#pair")
    expect(page.locator("#code")).to_be_visible()
    device.command("approve", role="web", code=page.inner_text("#code"), limited=True)
    device.command("approve", role="mcp", code=mcp.call("pair")["code"], limited=True)
    expect(page.locator("#empty")).to_contain_text("暂无可读会话")
    page.locator("#tools summary").click()
    expect(page.locator("#toolKind option")).to_have_count(3)
    assert not mcp.call("sessions_list")["items"]
    assert OPS.intersection(mcp.call("capabilities")["operations"]) == {"bytes_transform", "scripts_check", "plugin_actions"}
    for op in sorted(OPS - {"bytes_transform", "scripts_check", "plugin_actions"}):
        denied(mcp, op, EXAMPLES[op]["request"])
    assert all("actionRef" not in x for x in mcp.call("plugin_actions")["items"])
    page.select_option("#toolKind", "plugin_actions")
    select_action(page, "提取 JSON 字段")
    expect(page.locator("#toolPermission")).to_contain_text("当前无权调用")
    expect(page.locator("#toolRun")).to_be_hidden()
    page.select_option("#toolKind", "scripts_test")
    page.fill("#draftScript", FIXTURE["script"]["source"])
    expect(page.locator("#toolRun")).to_be_hidden()
    assert invoke(page, "scripts_check", "#toolCheck")["valid"]
    print("tag refresh, stale refs, client revocation and session-free grants passed", flush=True)


def exercise(device, executable):
    errors = []
    with device.start() as ready, ExitStack() as stack, sync_playwright() as pw:
        mcp = MCP(stack, [str(BUILD / "axiom-mcp"), "-port", str(ready["port"])])
        browser = pw.chromium.launch(executable_path=executable, headless=True)
        page = browser.new_page(viewport={"width": 1280, "height": 920})
        page.set_default_timeout(12000)
        page.on("pageerror", lambda err: errors.append(str(err)))
        try:
            page.goto("http://127.0.0.1:{}/".format(ready["port"]))
            page.click("#pair")
            expect(page.locator("#code")).to_be_visible()
            device.command("approve", role="web", code=page.inner_text("#code"))
            device.command("approve", role="mcp", code=mcp.call("pair")["code"])
            expect(page.locator("#rows tr").first).to_be_visible()
            page.click("#tools summary")
            byte_checks(page, mcp)
            proto_checks(page, mcp, ready["rpc"])
            draft_checks(page, mcp, ready["shop"])
            before, old = plugin_checks(page, mcp, ready["shop"], device)
            revocation_checks(page, mcp, device, before, old)
            assert not errors, errors
        except Exception:
            print("Browser errors:", errors)
            if page.locator("#workspace").is_visible():
                page.screenshot(path=BUILD / "failure.png")
            raise
        finally:
            browser.close()
    assert set(EXAMPLES) == OPS
    (BUILD / "examples.json").write_text(json.dumps(list(EXAMPLES.values()), ensure_ascii=False, indent=2) + "\n")
    print("All 12 operations passed on Android, Web and MCP.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--browser", help="Local Chromium or Edge executable. Defaults to Playwright Chromium.")
    args = parser.parse_args()
    if not __debug__:
        raise SystemExit("Do not disable Python assertions")
    BUILD.mkdir(parents=True, exist_ok=True)
    exercise(Device(args.serial), args.browser)
