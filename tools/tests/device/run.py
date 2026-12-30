"""Run one isolated NetLab/Android experiment. See tools/tests/device/README.md."""

import argparse
import concurrent.futures
import contextlib
import http.client
import ipaddress
import json
import os
import pathlib
import re
import secrets
import shlex
import socket
import subprocess
import threading
import time
import uuid
from collections import Counter

from verify import LAB, REQUEST_PREFIX, require, verify

APP = "dev.axiomcap.devicetest"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
BUILD = pathlib.Path("build/tests/device")


def wait_until(read, timeout=20):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        result = read()
        if result:
            return result
        time.sleep(0.15)
    raise TimeoutError("device did not reach the expected state")


class Device:
    def __init__(self, args, run):
        self.run = run
        self.prefix = ["adb", "-s", args.serial]
        self.folder = f"cache/{run}"
        self.peer = args.emulator_peer

    def adb(self, *cmd):
        return subprocess.check_output([*self.prefix, *cmd], timeout=20, text=True).strip()

    def test(self, stack, package, name, *, sleep=False, **params):
        command = [
            "am",
            "instrument",
            "-w",
            "-e",
            "class",
            package.removesuffix(".devicetest") + "." + name,
            "-e",
            "run",
            self.run,
        ]
        for key, value in params.items():
            command.extend(["-e", key, str(value)])
        prepare_sender = sleep and params.get("foreground") == "true"
        if prepare_sender:
            require(package == LAB, "only the sender can wait for sleep")
            command.extend(["-e", "waitForSleep", "true"])
        command.append(f"{package}.test/{RUNNER}")
        if sleep and not prepare_sender:
            # A second wireless ADB request may never arrive after screen-off.
            # Deliver the sleep, sampling and sender start together.
            require(package == LAB, "only the sender starts screen-off measurements")
            command = [
                f"input keyevent KEYCODE_SLEEP && sleep 1 && {self.request('begin')} && {shlex.join(command)}"
            ]
        log = BUILD / f"{self.run}-{name}.log"
        out = stack.enter_context(log.open("w"))
        proc = subprocess.Popen([*self.prefix, "shell", *command], stdout=out, stderr=subprocess.STDOUT)
        stack.callback(proc.terminate)

        def check():
            require(proc.wait(timeout=50) == 0 and "OK (1 test)" in log.read_text(), log)

        if prepare_sender:
            def ready():
                if proc.poll() is not None:
                    check()
                return self.adb("shell", f"run-as {LAB} sh -c 'if test -f {self.folder}-ready; then echo ok; fi'")

            wait_until(ready, timeout=15)
            self.adb(
                "shell",
                f"input keyevent KEYCODE_SLEEP && sleep 1 && {self.request('begin')} "
                f"&& run-as {LAB} touch {self.folder}-start",
            )
        return proc, check

    def read(self, name):
        # Use the app-private, run-specific directory. Never publish credentials in logs.
        data = self.adb(
            "shell",
            f"run-as {APP} sh -c 'if test -f {self.folder}/{name}; then cat {self.folder}/{name}; fi'",
        )
        return data and json.loads(data)

    def request(self, text):
        require(re.fullmatch("[a-z0-9 -]+", text), "invalid command")
        return f"run-as {APP} sh -c 'cd {self.folder} && echo {text} >in && mv in request'"

    def command(self, *parts):
        text = " ".join(parts)
        self.adb("shell", self.request(text))
        if text != "stop":
            wait_until(lambda: self.read("ack") == {"command": text})


class DeviceUnavailable(RuntimeError):
    pass


class Web:
    def __init__(self, port, handle):
        self.port = port
        self.handle = handle

    def call(self, op, data=None, disconnect=False, expected=200):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=15)
        headers = {"Origin": f"http://127.0.0.1:{self.port}", "Content-Type": "application/json"}
        headers["Authorization"] = "Bearer " + self.handle
        try:
            conn.request("POST", "/v1/" + op, json.dumps(data or {}).encode(), headers)
            if disconnect:
                # Closing the ADB tunnel while the request is still buffered
                # can discard it. Confirm delivery from the response headers,
                # then disconnect before reading the body.
                reply = conn.getresponse()
                reply.close()
                require(reply.status == 200, (op, reply.status))
                return
            response = conn.getresponse()
            body = json.load(response)
            if response.status == 502 and body.get("error") == "device_unavailable":
                raise DeviceUnavailable(op)
            require(response.status == expected, (op, response.status, body.get("error")))
            return body
        finally:
            conn.close()


class MCP:
    def __init__(self, stack, cmd):
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        stack.callback(self.proc.terminate)
        self.seq = 0
        self.rpc(
            "initialize",
            {
                "protocolVersion": "2025-11-25",
                "capabilities": {},
                "clientInfo": {"name": "axiomcap-tests", "version": "1"},
            },
        )
        self.rpc("notifications/initialized", {}, notify=True)

    def rpc(self, method, params, notify=False):
        self.seq += 1
        request = {"jsonrpc": "2.0", "method": method, "params": params}
        if not notify:
            request["id"] = self.seq
        self.proc.stdin.write(json.dumps(request) + "\n")
        self.proc.stdin.flush()
        if not notify:
            for line in self.proc.stdout:
                reply = json.loads(line)
                if reply.get("id") == self.seq:
                    return reply["result"]
            raise RuntimeError("stdio closed")

    def call(self, op, data=None):
        result = self.rpc("tools/call", {"name": op, "arguments": data or {}})
        if result.get("isError") and any(
            part.get("text") == "device_unavailable" for part in result.get("content", [])
        ):
            raise DeviceUnavailable(op)
        require(not result.get("isError"), (op, result.get("content")))
        return result["structuredContent"]


def compare_code(cmd, ready, decide, *, reject=False):
    """Only the isolated instrumentation APK may simulate the phone tap."""
    host = ready.get("lan", "").split("/")[0] or "127.0.0.1"
    with subprocess.Popen([*cmd, "connect", f"{host}:{ready['port']}"], stdout=subprocess.PIPE,
                          encoding="utf-8") as process:
        try:
            match = re.search(r"(\d{3}) (\d{3})$", process.stdout.readline().strip())
            require(match, "expected a fresh comparison code")
            decide("".join(match.groups()))
            require((process.wait(timeout=20) != 0) == reject, "unexpected pairing result")
        finally:
            if process.poll() is None:
                process.terminate()


def web_url(stack, cmd):
    proc = stack.enter_context(subprocess.Popen([*cmd, "web", "--no-open"], stderr=subprocess.PIPE, encoding="utf-8"))
    stack.callback(proc.terminate)
    url = re.search(r"http://127\.0\.0\.1:\d+/#(?:[A-Z2-7]{26,64})", proc.stderr.readline())
    require(url, "local browser helper failed to start")
    return url.group()


def connector(device):
    if device.peer:
        # Only the disposable peer can access the isolated virtual LAN.
        return ["adb", "-s", device.peer, "shell", "-T",
                "AXIOMCAP_MCP_HOME=/data/local/tmp/axiomcap-device-test-profile", "/data/local/tmp/axiomcap-device-test-mcp"]
    os.environ["AXIOMCAP_MCP_HOME"] = str((BUILD / "profile").resolve())
    return [str(BUILD / "axiomcap-mcp")]


def control(mcp, action, **args):
    result = mcp.call(action, args)
    if result["state"] == "pending":
        op = result["operationId"]
        result = wait_until(lambda: outcome(mcp, op))
    require(result["state"] == "succeeded" and result["action"] == action, result)
    require(not result["status"]["workspaceVisible"], "phone workspace reopened")
    return result


def working_refs(client, session):
    # MCP may cap each page below the phone's 80-row limit. Use each
    # client's own cursors to compare the same prefix after sending stops.
    request = {"source": "workingSet", "sessionId": session, "limit": 80}
    refs = []
    version = None
    seen = set()
    while len(refs) < request["limit"]:
        page = client.call("records_list", request)
        version = version or page["version"]
        require(version and version == page["version"], "working set changed during comparison")
        refs.extend(row["ref"] for row in page["items"])
        cursor = page.get("nextCursor")
        if not cursor:
            break
        require(cursor not in seen, "repeated working set cursor")
        seen.add(cursor)
        request = {**request, "cursor": cursor}
    return refs[:request["limit"]]


def packet_archive(mcp, session):
    # A new isolated run is the newest entry. Do not use a different
    # session if the writer is still closing this one.
    for item in mcp.call("sessions_list")["items"]:
        if item["sessionId"] == session and item["historyStatus"] == "closed":
            return item
    return None


def clients(device, stack, ready, headless=False, packets=False):
    cmd = connector(device)
    if not ready["lan"]:
        tcp = f"tcp:{ready['port']}"
        device.adb("forward", "--no-rebind", tcp, tcp)
        stack.callback(device.adb, "forward", "--remove", tcp)
    compare_code(cmd, ready, lambda code: device.command("approve", code))
    url, handle = web_url(stack, cmd).split("/#")
    web = Web(int(url.rsplit(":", 1)[1]), handle)
    if device.peer:
        peer = ["adb", "-s", device.peer]
        tcp = f"tcp:{web.port}"
        subprocess.run([*peer, "forward", "--no-rebind", tcp, tcp], check=True)
        stack.callback(subprocess.run, [*peer, "forward", "--remove", tcp], check=True)
    mcp = MCP(stack, [*cmd, "serve"])
    if headless:
        matches = mcp.call("capture_apps", {"query": "NetLab"})
        require(any(item["packageName"] == LAB for item in matches["items"]), "missing NetLab")
        saved = mcp.call("config_get")
        require(saved["config"]["target"] == {"mode": "include", "packages": [LAB]}, "unexpected saved target")
        options = {"packets": True} if packets else {}
        if packets:
            require(mcp.call("capabilities").get("packetRecording"), "missing packet option")
        check = mcp.call("capture_preflight", options)
        require(check["ready"] and check["backend"] == "vpn" and not check["status"]["workspaceVisible"], check)
        require(check["targetMode"] == "include" and check["packageName"] == LAB and check["packageCount"] == 1, check)
        require(check.get("packets", False) == packets, "wrong preflight packet setting")
        start = control(mcp, "capture_start", **options)
        require(start["status"].get("packets", False) == packets, "wrong active packet setting")
        require(mcp.call("config_get")["savedRevision"] == saved["savedRevision"], "start changed saved scope")
        require(start["status"]["packageName"] == LAB and start["status"]["running"], start)
        require(web.call("operations_get", {"operationId": start["operationId"]}) == start, "receipt mismatch")
        ready["session"] = session = start["status"]["sessionId"]
        require(control(mcp, "capture_pause", sessionId=session)["status"]["capturePaused"], "pause failed")
        require(control(mcp, "capture_mark", sessionId=session, label="NetLab")["moment"]["Label"] == "NetLab", "missing mark")
        require(not control(mcp, "capture_resume", sessionId=session)["status"]["capturePaused"], "resume failed")
    for client in (web, mcp):
        status = client.call("capture_status")
        require(
            status["standby"] and not status["workspaceVisible"] and status["sessionId"] == ready["session"],
            status,
        )
    return web, mcp


def query(client, session, history, stop, expected=None):
    cursors = {}
    count = 0
    interruptions = 0
    resumed = Counter()
    filters = [{"upstreamCode": 200}, {"clientCode": 200}, {"isFailure": False}]
    offsets = [0] * len(filters)
    scans = [0] * len(filters)
    version = None
    while not stop.is_set():
        index = count % len(filters)
        req = {
            "sessionId": history or session,
            "source": "closedHistory" if history else "workingSet",
            "limit": 80,
        }
        if history:
            req["filter"] = filters[index]
            if cursors.get(index):
                req["cursor"] = cursors[index]
        try:
            result = client.call("records_list", req)
        except DeviceUnavailable:
            # Preserve the intended read load after a transient outage.
            # Never retry a mutation. The verifier still fails this run.
            interruptions += 1
            stop.wait(0.5)
            continue
        if "cursor" in req:
            resumed[index] += 1
        require(all(row["ref"]["sessionId"] == req["sessionId"] for row in result["items"]), "wrong session")
        cursors[index] = result.get("nextCursor")
        if expected is not None:
            # All three selectors match every row of a verified NetLab run.
            # Compare even the last partial traversal to the phone's archive.
            version = version or result["version"]
            require(
                version and version == result["version"] and result["total"] == len(expected)
                and not result.get("incomplete"),
                "history version or coverage changed",
            )
            ids = [row["ref"]["recordId"] for row in result["items"]]
            start = offsets[index]
            require(ids == expected[start : start + len(ids)], "history page mismatch")
            offsets[index] += len(ids)
            if not cursors[index]:
                require(result["scanComplete"] and offsets[index] == len(expected), "short history scan")
                scans[index] += 1
                offsets[index] = 0
        count += 1
        stop.wait(0.5)
    require(count > 0 and (not history or len(resumed) == 3), "not enough pages for the test")
    stats = {"queries": count, "continued": sum(resumed.values()), "interruptions": interruptions}
    if expected is not None:
        stats.update(scans=scans, historyRows=len(expected))
    return stats


def slow(ready, stop):
    # Occupy one pre-handshake slot, on either transport, without credentials.
    count = 0
    while not stop.is_set():
        host = ready["lan"].split("/")[0] or "127.0.0.1"
        with socket.create_connection((host, ready["port"]), timeout=5):
            count += 1
            stop.wait(2)
    return {"disconnected": count}


def outcome(client, op):
    result = client.call("operations_get", {"operationId": op})
    require(result["operationId"] == op, "operation id changed")
    if result["state"] in ("preparing", "pending", "executing"):
        return None
    require(result["state"] in ("succeeded", "failed"), (result["state"], result.get("error")))
    return result


def mutate(web, mcp, session, pool):
    source = "workingSet"
    listing = {"source": source, "sessionId": session}
    row = wait_until(lambda: web.call("records_list", listing)["items"])[0]
    lookup = {"source": source, "ref": row["ref"]}

    # Both front ends now share one identity. A retry on the other
    # transport must resolve the breakpoint once and share its receipt.
    detail = web.call("records_get", lookup)
    require(detail.get("pending", {}).get("stage") == "request", "no request breakpoint")
    op = str(uuid.uuid4())
    args = dict(lookup, revision=detail["revision"], operationId=op, stage="request", decision="pass")
    jobs = [pool.submit(c.call, "pending_resolve", args) for c in (web, mcp)]
    for job in jobs:
        require(job.result()["operationId"] == op, "unexpected operation ID")
    resolved = wait_until(lambda: outcome(web, op))
    require(resolved == outcome(mcp, op) and resolved["state"] == "succeeded", "resolution receipt differs")

    def replayable():
        detail = web.call("records_get", lookup)
        return detail if "request" in detail.get("replayVariants", []) else None

    detail = wait_until(replayable)
    op = str(uuid.uuid4())
    web.call(
        "records_replay",
        dict(lookup, revision=detail["revision"], operationId=op, variant="request"),
        disconnect=True,
    )
    # Never resubmit an ambiguous request. Recover the receipt via MCP.
    replay = wait_until(lambda: outcome(mcp, op))
    require(
        replay == outcome(web, op)
        and replay["state"] == "succeeded"
        and replay["sourceRecordId"] == row["ref"]["recordId"],
        "replay outcome changed",
    )
    return [resolved, replay]


def execute(args):
    expected = None
    if args.history_file:
        previous = json.loads(args.history_file.read_text())
        args.history = verify(previous, saved_report=True)["session"]
        expected = [row["record"] for row in previous["capture"]["rows"]]
        require(len(expected) > 80, "use a verified archive with multiple pages")
    run = secrets.token_hex(6)
    device = Device(args, run)
    print("Running", run, args.mode, flush=True)
    with contextlib.ExitStack() as stack:
        app, check_app = device.test(
            stack,
            APP,
            "CaptureTest",
            mode=args.mode,
            lan=str(args.lan).lower(),
            history=args.history or "none",
        )

        def ready_state():
            if app.poll() is not None:
                check_app()
            return device.read("ready")

        ready = wait_until(ready_state, timeout=40)
        stop = threading.Event()
        pool = stack.enter_context(concurrent.futures.ThreadPoolExecutor(max_workers=3))
        disconnect = threading.Event()
        stack.callback(disconnect.set)
        stack.callback(stop.set)
        tasks = []
        outcomes = []
        refs = []
        read_error = None
        remote_stop_ms = None
        packet_status = None
        packet_archive_status = None
        try:
            if args.mode == "headless" and args.sleep and not args.foreground_sender:
                device.adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
                wait_until(lambda: "mWakefulness=Asleep" in device.adb("shell", "dumpsys", "power"))
            if args.mode not in ("off", "standby"):
                web, mcp = clients(device, stack, ready, args.mode == "headless", args.packets)
            if not args.sleep:
                device.command("begin")
            if args.mode in ("live", "history", "slow"):
                tasks = [pool.submit(query, c, ready["session"], args.history, stop, expected) for c in (web, mcp)]
                if args.mode == "slow":
                    tasks.append(pool.submit(slow, ready, disconnect))
            lab, check_lab = device.test(
                stack,
                LAB,
                "TrafficTest",
                sleep=args.sleep,
                host=args.host,
                count=args.count,
                interval=args.interval,
                foreground=str(args.foreground_sender).lower(),
            )
            if args.mode == "mutate":
                outcomes = mutate(web, mcp, ready["session"], pool)
            lab.wait(timeout=args.count * args.interval / 1000 + 150)
            check_lab()
            stop.set()
            try:
                if args.mode not in ("off", "standby"):
                    for task in tasks[:2]:
                        task.result()
                    # Compare only after the sender has drained. Queries during a
                    # changing capture can legitimately see different revisions.
                    for client in (web, mcp):
                        refs.append(working_refs(client, ready["session"]))
                    if args.mode == "headless":
                        if args.packets:
                            def recorded():
                                status = mcp.call("capture_status")
                                return status if status.get("packetCount") or status.get("packetIssue") else None

                            packet_status = wait_until(recorded, timeout=5)
                        before = time.monotonic()
                        stopped = control(mcp, "capture_stop", sessionId=ready["session"])["status"]
                        remote_stop_ms = round((time.monotonic() - before) * 1000)
                        require(stopped["mode"] == "off" and stopped["standby"], stopped)
                        if args.packets:
                            require(not stopped["packets"], "packet option active after stop")
                            require(not mcp.call("capture_preflight")["packets"], "packet option persisted")
                            packet_archive_status = wait_until(lambda: packet_archive(mcp, ready["session"]))
            except (OSError, RuntimeError, http.client.HTTPException, ValueError, KeyError) as error:
                # A query failure does not imply a lost recording. Preserve
                # the sender, echo and archive evidence before failing the run.
                read_error = error
        finally:
            stop.set()
            device.command("stop")
            check_app()
            disconnect.set()
        results = []
        for task in tasks:
            if error := task.exception():
                read_error = read_error or error
            else:
                results.append(task.result())
        sent = device.adb("exec-out", "run-as", LAB, "cat", device.folder)
        receipts = [
            [fields[0], fields[2]]
            for line in args.log.read_text().splitlines()
            if len(fields := line.split()) == 3 and fields[2].startswith(f"{REQUEST_PREFIX}/{run}/")
        ]
        data = {
            "run": run,
            "mode": args.mode,
            "count": args.count,
            "interval": args.interval,
            "sleep": args.sleep,
            "foregroundSender": args.foreground_sender,
            "power": args.power,
            "clients": results,
            "outcomes": outcomes,
            "host": args.host,
            "lan": args.lan,
            "refs": refs,
            "history": args.history,
            "historyRows": len(expected) if expected is not None else None,
            "sent": [json.loads(row) for row in sent.splitlines()],
            "received": receipts,
            "capture": device.read("result"),
        }
        if args.mode == "headless":
            # The host stopped capture before the phone inspected its archive.
            data["capture"].update(stop=remote_stop_ms, seal=None)
        if args.packets:
            data["packetStatus"] = packet_status
            data["packetArchive"] = packet_archive_status
        if read_error:
            data["clientFailure"] = type(read_error).__name__
        (BUILD / f"{run}.json").write_text(json.dumps(data, ensure_ascii=False))
        if read_error:
            raise read_error
        print(json.dumps(verify(data)), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--host", required=True, type=lambda s: str(ipaddress.IPv4Address(s)))
    parser.add_argument("--log", required=True, type=pathlib.Path)
    parser.add_argument(
        "--mode", choices=["off", "standby", "live", "history", "slow", "mutate", "headless"], required=True
    )
    history = parser.add_mutually_exclusive_group()
    history.add_argument("--history")
    history.add_argument("--history-file", type=pathlib.Path, help="check each page against a prior verified run")
    parser.add_argument("--lan", action="store_true")
    parser.add_argument("--emulator-peer", help="run both LAN clients on a second emulator")
    parser.add_argument("--sleep", action="store_true")
    parser.add_argument("--packets", action="store_true", help="record one headless NetLab run with TCP/UDP packets")
    parser.add_argument("--foreground-sender", action="store_true", help="foreground isolated NetLab only")
    parser.add_argument("--power", choices=["usb", "unplugged"], help="require the same supply at every sample")
    parser.add_argument("--count", type=int, default=600)
    parser.add_argument("--interval", type=int, default=1000)
    args = parser.parse_args()
    require(not args.packets or args.mode == "headless", "--packets requires --mode headless")
    if args.emulator_peer:
        require(
            args.lan
            and args.mode in ("live", "history", "headless")
            and args.serial != args.emulator_peer
            and all(re.fullmatch(r"emulator-[0-9]+", s) for s in (args.serial, args.emulator_peer)),
            "use two emulators with --lan and live, history or headless",
        )
    require(
        (args.mode == "history") == bool(args.history or args.history_file)
        and (not args.history or re.fullmatch("[0-9a-f]{24}", args.history)),
        "supply a closed session for history only",
    )
    require(args.log.is_file(), "start NetLab echo with output redirected to --log")
    require(args.mode != "mutate" or (args.count == 1 and not args.lan), "mutate needs ADB and --count 1")
    require(
        1 <= args.count <= 10000
        and 10 <= args.interval <= 10000
        and args.count * args.interval <= 25 * 60_000,
        "invalid schedule",
    )
    execute(args)
