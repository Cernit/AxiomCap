"""Recheck saved local experiment results without touching a device."""

import json
import math
import pathlib
import sys
from collections import Counter

LAB = "dev.netlab.devicetest"
REQUEST_PREFIX = "/device-test"


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def percentiles(values):
    values = sorted(values)
    return [values[math.ceil(p * len(values)) - 1] for p in (0.95, 0.99)]


def port_reuses(sent):
    """Count successful connections from the same port less than 60 s apart."""
    seen = {}
    count = 0
    for request in sent:
        port = request.get("port")
        if not port:
            return None  # older results did not retain source ports
        at = request["offset"]
        if port in seen and at - seen[port] < 60000:
            count += 1
        seen[port] = at
    return count


def verify(data, *, saved_report=False):
    require(not data.get("clientFailure"), "incomplete client reads")
    run, mode = data["run"], data["mode"]
    result, sent = data["capture"], data["sent"]
    disk, live, status = result["rows"], result["live"], result["status"]
    lab, prefix = LAB, REQUEST_PREFIX
    # Only saved reports can use the original package and URL prefix together.
    if saved_report and status["Target"] == "dev.netlab.phase7":
        lab, prefix = status["Target"], "/phase7"
    copies = 2 if mode == "mutate" else 1
    require(
        len(sent) == data["count"] and all(s.get("code") == 200 and "error" not in s for s in sent),
        "sender failures",
    )
    require(
        all(s.get("id") for s in sent) and len({s["id"] for s in sent}) == len(sent),
        "invalid sender ids",
    )
    expected = Counter((s["id"], s["path"]) for s in sent * copies)
    require(
        [s["path"] for s in sent] == [f"{prefix}/{run}/{i}" for i in range(data["count"])],
        "unexpected schedule",
    )
    require(expected == Counter(map(tuple, data["received"])), "echo receipt mismatch")
    require(
        expected == Counter((s.get("id"), s["path"]) for s in disk), "extra, missing or duplicate records"
    )
    require(
        not status["Active"]
        and len(disk) == status["Count"] == len({s["record"] for s in disk})
        and all(s["code"] == 200 and s["record"] for s in disk),
        "incomplete archive",
    )
    require(
        status["Replays"] == sum(bool(row["parent"]) for row in disk) == copies - 1,
        "unexpected replay count",
    )
    require(
        status["Target"] == lab and status["Backend"] == "vpn" and not status["Issue"], "unexpected capture"
    )
    require(
        not any(status[k] for k in ("Missed", "BodyMisses", "QueueRefused", "PendingBytes", "Closing")),
        "recording losses",
    )
    if "packetStatus" in data:
        remote, saved = data["packetStatus"], status.get("Packets")
        require(remote and saved and remote["packets"] and remote["sessionId"] == status["ID"], "missing packet recording")
        require(
            0 < remote["packetCount"] <= saved["Count"] and 0 < remote["packetFlows"] <= saved["Flows"],
            "packet counts disagree with archive",
        )
        require(
            not remote["packetMissed"] and not remote.get("packetIssue")
            and not any(saved[k] for k in ("QueueDrops", "StorageDrops", "FlowDrops", "Invalid", "Issue")),
            "packet recording losses",
        )
        final = data["packetArchive"]
        require(
            final["sessionId"] == status["ID"] and final["historyStatus"] == "closed" and final["packets"]
            and final["packetCount"] == saved["Count"] and final["packetFlows"] == saved["Flows"]
            and final["packetMissed"] == 0,
            "MCP final packet counts disagree with archive",
        )
    require(result["dropped"] == len(disk) - len(live) == max(0, len(disk) - 500), "unexpected eviction")
    require(
        Counter((r["record"], r["path"]) for r in live)
        == Counter((r["record"], r["path"]) for r in disk[:500]),
        "working set mismatch",
    )
    require(
        all(r["ip"] == data["host"] and r["app"] == lab for r in disk if not r["parent"]), "unexpected origin"
    )
    if mode in ("live", "history", "slow"):
        readers = data["clients"][:2]
        require(len(readers) == 2 and all(r["queries"] > 0 for r in readers), "missing concurrent queries")
        require(not any(r.get("interruptions") for r in readers), "interrupted client reads")
        if mode == "history":
            require(all(r["continued"] >= 3 for r in readers), "missing history continuations")
            if data.get("historyRows") is not None:
                require(
                    all(
                        r.get("historyRows") == data["historyRows"]
                        and len(r.get("scans", [])) == 3
                        and min(r["scans"]) > 0
                        for r in readers
                    ),
                    "both readers must complete all three history scans",
                )
        if mode == "slow":
            require(
                len(data["clients"]) == 3 and data["clients"][2]["disconnected"] > 0, "missing slow reader"
            )
    if mode not in ("off", "standby"):
        require(
            len(data["refs"]) == 2
            and data["refs"][0] == data["refs"][1]
            and all(row["sessionId"] == status["ID"] for row in data["refs"][0])
            and all(
                [ref["recordId"] for ref in page] == [r["record"] for r in live[:80]] for page in data["refs"]
            ),
            "clients disagree with the phone",
        )
    if mode == "mutate":
        audit = {item["operationId"]: item for item in result["audit"]}
        outcomes = data["outcomes"]
        if "decisions" in result:
            # Preserve the ability to validate archived runs from before
            # the Web and MCP clients shared a computer identity.
            decisions = {item["op"]: item["decision"] for item in result["decisions"]}
            require(
                len(result["decisions"]) == 3
                and len(result["audit"]) == len(audit) == 3
                and decisions.keys() == audit.keys()
                and len(outcomes) == 3
                and {op["operationId"] for op in outcomes} == set(audit)
                and [op["action"] for op in outcomes] == ["pending_resolve", "pending_resolve", "records_replay"]
                and sorted(op["state"] for op in outcomes[:2]) == ["failed", "succeeded"]
                and all(op.get("error") == "revision_conflict" for op in outcomes[:2] if op["state"] == "failed")
                and all(decisions[op["operationId"]] == op["state"] for op in outcomes[:2])
                and decisions[outcomes[-1]["operationId"]] in ("executing", "succeeded")
                and outcomes[-1]["state"] == "succeeded"
                and all(
                    audit[op["operationId"]]["client"] == role
                    and all(audit[op["operationId"]].get(k) == op.get(k) for k in ("action", "state", "error"))
                    for op, role in zip(outcomes, ("web", "mcp", "web"))
                ),
                "phone/client disagreement",
            )
        else:
            require(
                len(result["audit"]) == len(audit) == len(outcomes) == 2
                and [op["action"] for op in outcomes] == ["pending_resolve", "records_replay"]
                and {op["operationId"] for op in outcomes} == set(audit)
                and len({event["peerId"] for event in audit.values()}) == 1
                and all(
                    op["state"] == "succeeded"
                    and all(audit[op["operationId"]].get(k) == op.get(k) for k in ("action", "state", "error"))
                    for op in outcomes
                ),
                "phone/client disagreement",
            )
        replay = outcomes[-1]
        require(
            all(op["recordId"] == replay["sourceRecordId"] for op in outcomes[:-1])
            and [r["record"] for r in disk if not r["parent"]] == [replay["sourceRecordId"]]
            and [(r["record"], r["parent"]) for r in disk if r["parent"]]
            == [(replay["recordId"], replay["sourceRecordId"])],
            "wrong replay child",
        )
    samples = result["samples"]
    require(len(samples) >= 2, "missing samples")
    first, last = samples[0], samples[-1]
    gaps = [samples[i]["at"] - samples[i - 1]["at"] for i in range(1, len(samples))]
    ms = last["at"] - first["at"]
    require(ms > 0 and min(gaps) >= 0, "invalid sampling window")
    screen_off = all(not s["interactive"] for s in samples)
    if data.get("sleep"):
        require(screen_off, "screen on during screen-off measurement")
    supplies = sorted({s.get("plugged", -1) for s in samples})
    if data.get("power"):
        require(supplies == [{"usb": 2, "unplugged": 0}[data["power"]]], "unexpected power source")
        if data["power"] == "unplugged":
            require(not any(s["charging"] for s in samples), "charging during discharge measurement")
    return {
        "run": run,
        "session": status["ID"],
        "mode": mode,
        "count": len(disk),
        **({"packets": status["Packets"]["Count"]} if "packetStatus" in data else {}),
        "elapsed": ms,
        "e2e": percentiles(s["ms"] for s in sent),
        "forward": percentiles(s["ms"] for s in disk),
        "dropped": result["dropped"],
        "peakBytes": status["PeakPendingBytes"],
        "cpu": round(100 * (last["cpu"] - first["cpu"]) / ms, 2),
        "pssKiB": max(s["pss"] for s in samples),
        "gc": [last[k] - first[k] for k in ("artGc", "goGc")],
        "screenOff": screen_off,
        "samples": len(samples),
        "maxSampleGap": max(gaps),
        "uptime": last["uptime"] - first["uptime"] if "uptime" in first else None,
        "lockedSamples": sum(bool(s.get("locked")) for s in samples),
        "idleSamples": sum(bool(s.get("idle")) for s in samples),
        "plugged": supplies,
        "charging": any(s["charging"] for s in samples),
        "percent": [first["percent"], last["percent"]],
        "charge": [first["charge"], last["charge"]],
        "stop": result["stop"],
        "seal": result["seal"],
        "clients": data["clients"],
        "reusedPorts": port_reuses(sent),
        "maxLag": max(s["offset"] - i * data["interval"] for i, s in enumerate(sent)),
    }


if __name__ == "__main__":
    for name in sys.argv[1:]:
        print(json.dumps(verify(json.loads(pathlib.Path(name).read_text()), saved_report=True)))
