"""Run one isolated NetLab/Android experiment. See docs/design/CORE-DEVICE.md."""

import argparse
import concurrent.futures
import contextlib
import http.client
import ipaddress
import json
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

from verify import LAB, require, verify

APP = "dev.axiomcap.phase7"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
BUILD = pathlib.Path("build/phase7")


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
            package.removesuffix(".phase7") + "." + name,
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
    def __init__(self, port):
        self.port = port
        self.token = ""

    def call(self, op, data=None, disconnect=False, expected=200):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=15)
        headers = {"Origin": f"http://127.0.0.1:{self.port}", "Content-Type": "application/json"}
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        try:
            conn.request("POST", "/v1/" + op, json.dumps(data or {}).encode(), headers)
            if disconnect:
                # Closing the ADB tunnel while the request is still buffered
                # can discard it. Confirm delivery from the response headers,
                # then disconnect before reading the body or approving on-device.
                reply = conn.getresponse()
                reply.close()
                require(reply.status == 200, (op, reply.status))
                return
            response = conn.getresponse()
            body = json.load(response)
            if response.status == 502 and body.get("error") == "device_unavailable":
                raise DeviceUnavailable(op)
            require(response.status == expected, (op, response.status, body.get("error")))
            if op == "pair":
                self.token = body.pop("token")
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
                "clientInfo": {"name": "phase7", "version": "1"},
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


def web_connection(device, stack, ready):
    binary = str(BUILD / "axiom-mcp")
    port = ready["port"]
    if ready["lan"]:
        address = ready["lan"].split("/")[0]
        # The host has no route into the emulator's virtual Wi-Fi subnet.
        # Run the same connector on a second emulator, within that subnet.
        if device.peer:
            peer = ["adb", "-s", device.peer]
            binary = "/data/local/tmp/axiom7-mcp"
        cmd = [binary, "-lan", f"{address}:{port}", "-pin", ready["pin"]]
        if device.peer:
            cmd = [*peer, "shell", "-T", *cmd]
        proxy = subprocess.Popen([*cmd, "-web"], stderr=subprocess.PIPE, text=True)
        stack.callback(proxy.terminate)
        url = proxy.stderr.readline()
        match = re.search(r"http://127\.0\.0\.1:(\d+)/", url)
        require(match, url)
        web = Web(int(match[1]))
        if device.peer:
            tcp = f"tcp:{web.port}"
            subprocess.run([*peer, "forward", "--no-rebind", tcp, tcp], check=True)
            stack.callback(subprocess.run, [*peer, "forward", "--remove", tcp], check=True)
    else:
        # ADB Web checks Host and Origin against the device port.
        device.adb("forward", "--no-rebind", f"tcp:{port}", f"tcp:{port}")
        stack.callback(device.adb, "forward", "--remove", f"tcp:{port}")
        web = Web(port)
        cmd = [binary, "-port", str(port)]
    return web, cmd


def clients(device, stack, ready):
    web, cmd = web_connection(device, stack, ready)
    mcp = MCP(stack, cmd)
    device.command("approve", "web", web.call("pair", {"client": "web"})["code"])
    device.command("approve", "mcp", mcp.call("pair")["code"])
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


def slow(ready, web, stop):
    # A partial upload occupies one reader until disconnect or the 5 s timeout.
    count = 0
    while not stop.is_set():
        host = ready["lan"].split("/")[0] or "127.0.0.1"
        with socket.create_connection((host, ready["port"]), timeout=5) as conn:
            # A LAN socket stalls before TLS, without sending any credentials.
            # On loopback, hold an authenticated upload open after the first byte.
            if not ready["lan"]:
                origin = f"127.0.0.1:{ready['port']}"
                conn.sendall(
                    (
                        f"POST /v1/capabilities HTTP/1.1\r\nHost: {origin}\r\nOrigin: http://{origin}\r\n"
                        f"Authorization: Bearer {web.token}\r\n"
                        "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{"
                    ).encode()
                )
            count += 1
            stop.wait(2)
    return {"disconnected": count}


def outcome(client, op):
    result = client.call("operations_get", {"operationId": op})
    require(result["operationId"] == op, "operation id changed")
    if result["state"] in ("preparing", "pending", "executing"):
        return None
    require(result["state"] in ("succeeded", "failed"), "unknown operation state")
    return result


def mutate(device, web, mcp, session, pool):
    source = "workingSet"
    listing = {"source": source, "sessionId": session}
    row = wait_until(lambda: web.call("records_list", listing)["items"])[0]
    lookup = {"source": source, "ref": row["ref"]}

    def resolve(client):
        detail = client.call("records_get", lookup)
        require(detail.get("pending", {}).get("stage") == "request", "no request breakpoint")
        op = str(uuid.uuid4())
        result = client.call(
            "pending_resolve",
            dict(lookup, revision=detail["revision"], operationId=op, stage="request", decision="pass"),
        )
        require(result["state"] == "pending", "unexpected preapproval")
        return op

    jobs = [pool.submit(resolve, c) for c in (web, mcp)]
    a, b = [job.result() for job in jobs]
    device.command("decide", a, b)
    outcomes = [wait_until(lambda: outcome(web, a)), wait_until(lambda: outcome(mcp, b))]
    require(sorted(item["state"] for item in outcomes) == ["failed", "succeeded"], outcomes)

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
    # Never resubmit an ambiguous request. Confirm only this exact operation.
    device.command("decide", op)
    replay = wait_until(lambda: outcome(web, op))
    require(
        replay == outcome(web, op)
        and replay["state"] == "succeeded"
        and replay["sourceRecordId"] == row["ref"]["recordId"],
        "replay outcome changed",
    )
    return outcomes + [replay]


def execute(args):
    expected = None
    if args.history_file:
        previous = json.loads(args.history_file.read_text())
        args.history = verify(previous)["session"]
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
        try:
            if args.mode not in ("off", "standby"):
                web, mcp = clients(device, stack, ready)
            if not args.sleep:
                device.command("begin")
            if args.mode in ("live", "history", "slow", "guard"):
                tasks = [pool.submit(query, c, ready["session"], args.history, stop, expected) for c in (web, mcp)]
                if args.mode == "slow":
                    tasks.append(pool.submit(slow, ready, web, disconnect))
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
                outcomes = mutate(device, web, mcp, ready["session"], pool)
            lab.wait(timeout=args.count * args.interval / 1000 + 150)
            check_lab()
            stop.set()
            try:
                if args.mode not in ("off", "standby"):
                    for task in tasks[:2]:
                        task.result()
                    # Compare only after the sender has drained. Queries during a
                    # changing capture can legitimately see different revisions.
                    request = {"source": "workingSet", "sessionId": ready["session"], "limit": 80}
                    for client in (web, mcp):
                        page = client.call("records_list", request)
                        refs.append([row["ref"] for row in page["items"]])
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
            if len(fields := line.split()) == 3 and fields[2].startswith(f"/phase7/{run}/")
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
        "--mode", choices=["off", "standby", "live", "history", "slow", "guard", "mutate"], required=True
    )
    history = parser.add_mutually_exclusive_group()
    history.add_argument("--history")
    history.add_argument("--history-file", type=pathlib.Path, help="check each page against a prior verified run")
    parser.add_argument("--lan", action="store_true")
    parser.add_argument("--emulator-peer", help="run both LAN clients on a second emulator")
    parser.add_argument("--sleep", action="store_true")
    parser.add_argument("--foreground-sender", action="store_true", help="foreground isolated NetLab only")
    parser.add_argument("--power", choices=["usb", "unplugged"], help="require the same supply at every sample")
    parser.add_argument("--count", type=int, default=600)
    parser.add_argument("--interval", type=int, default=1000)
    args = parser.parse_args()
    if args.emulator_peer:
        require(
            args.lan
            and args.mode in ("live", "history", "guard")
            and args.serial != args.emulator_peer
            and all(re.fullmatch(r"emulator-[0-9]+", s) for s in (args.serial, args.emulator_peer)),
            "use two emulators with --lan and live, history or guard",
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
