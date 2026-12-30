import unittest
from unittest.mock import Mock

from run import DeviceUnavailable, outcome, query, working_refs
from verify import LAB, percentiles, port_reuses, verify


def fixture(count, *, lab=LAB, prefix="/device-test"):
    sent = [
        {"id": str(i), "path": f"{prefix}/test/{i}", "code": 200, "ms": i, "offset": i * 10}
        for i in range(count)
    ]
    disk = [dict(row, record=row["id"], app=lab, ip="10.0.2.2", parent="") for row in reversed(sent)]
    status = {
        "ID": "s",
        "Target": lab,
        "Backend": "vpn",
        "Count": count,
        "Active": False,
        "Replays": 0,
        "Issue": "",
        "Missed": 0,
        "BodyMisses": 0,
        "QueueRefused": 0,
        "PendingBytes": 0,
        "PeakPendingBytes": 123,
        "Closing": False,
    }
    sample = {
        "cpu": 1,
        "pss": 5000,
        "artGc": 0,
        "goGc": 0,
        "interactive": False,
        "charging": False,
        "percent": 25,
        "charge": 10,
    }
    return {
        "run": "test",
        "mode": "off",
        "clients": [],
        "host": "10.0.2.2",
        "count": count,
        "sent": sent,
        "interval": 10,
        "received": [(s["id"], s["path"]) for s in sent],
        "capture": {
            "rows": disk,
            "status": status,
            "live": disk[:500],
            "dropped": max(count - 500, 0),
            "samples": [dict(sample, at=0), dict(sample, at=count * 10)],
            "stop": 1,
            "seal": 2,
        },
    }


class VerificationTest(unittest.TestCase):
    def test_old_package_and_path_are_only_valid_together_in_saved_reports(self):
        old = fixture(2, lab="dev.netlab.phase7", prefix="/phase7")
        self.assertEqual(verify(old, saved_report=True)["count"], 2)
        with self.assertRaises(RuntimeError):
            verify(old)
        with self.assertRaises(RuntimeError):
            verify(fixture(2, lab="dev.netlab.phase7"), saved_report=True)
        with self.assertRaises(RuntimeError):
            verify(fixture(2, prefix="/phase7"), saved_report=True)

    def test_compare_working_set_across_mcp_page_limits(self):
        rows = [{"ref": {"sessionId": "s", "recordId": str(i)}} for i in range(90)]
        for count in (25, 90):
            for size in (10, 80):
                client = Mock()
                client.call.side_effect = [
                    {"version": "v", "items": rows[i:min(i + size, count)],
                     "nextCursor": str(i + size) if i + size < count else ""}
                    for i in range(0, count, size)
                ]
                self.assertEqual(working_refs(client, "s"), [row["ref"] for row in rows[:min(count, 80)]])
                for i, call in enumerate(client.call.call_args_list):
                    expected = {"sessionId": "s", "source": "workingSet", "limit": 80}
                    if i:
                        expected["cursor"] = str(i * size)
                    self.assertEqual(call.args, ("records_list", expected))

    def test_working_set_rejects_changed_versions_and_repeated_cursors(self):
        for version, error in (("different", "changed"), ("v", "repeated")):
            client = Mock()
            page = {"version": "v", "items": [], "nextCursor": "cursor"}
            client.call.side_effect = [page, dict(page, version=version)]
            with self.assertRaisesRegex(RuntimeError, error):
                working_refs(client, "s")

    def test_remote_packets_match_sealed_session(self):
        data = fixture(5)
        data["packetStatus"] = dict(packets=True, sessionId="s", packetCount=9, packetFlows=1, packetMissed=0)
        data["packetArchive"] = dict(data["packetStatus"], historyStatus="closed", packetCount=10)
        saved = dict(Count=10, Flows=1, QueueDrops=0, StorageDrops=0, FlowDrops=0, Invalid=0, Issue="")
        data["capture"]["status"]["Packets"] = saved
        self.assertEqual(verify(data)["packets"], 10)
        for field, value in (("Count", 8), ("QueueDrops", 1), ("Issue", "storage")):
            data["capture"]["status"]["Packets"] = {**saved, field: value}
            with self.assertRaisesRegex(RuntimeError, "packet"):
                verify(data)
        data["capture"]["status"]["Packets"] = saved
        data["packetArchive"]["packetCount"] = 9
        with self.assertRaisesRegex(RuntimeError, "final packet counts"):
            verify(data)
        data["packetArchive"]["packetCount"] = 10
        data["packetStatus"]["sessionId"] = "other"
        with self.assertRaisesRegex(RuntimeError, "missing packet"):
            verify(data)

    def test_replay_waits_for_terminal_state_without_resubmission(self):
        client = Mock()
        for state in ("preparing", "pending", "executing", "succeeded", "failed"):
            result = {"state": state, "operationId": "original"}
            client.call.return_value = result
            self.assertEqual(outcome(client, "original"), result if state in ("succeeded", "failed") else None)
            client.call.assert_called_once_with("operations_get", {"operationId": "original"})
            client.reset_mock()
        with self.assertRaisesRegex(RuntimeError, "operation id changed"):
            outcome(client, "different")

    def test_screen_and_supply_checked_throughout_measurement(self):
        data = dict(fixture(5), sleep=True, power="usb")
        samples = data["capture"]["samples"]
        samples.insert(1, dict(samples[0], at=20))
        for sample in samples:
            sample.update(plugged=2, locked=True, uptime=sample["at"])
        self.assertEqual(verify(data)["maxSampleGap"], 30)
        samples[1]["interactive"] = True
        with self.assertRaisesRegex(RuntimeError, "screen on"):
            verify(data)
        samples[1].update(interactive=False, plugged=0)
        with self.assertRaisesRegex(RuntimeError, "power source"):
            verify(data)
        for sample in samples:
            sample["plugged"] = 0
        samples[1]["charging"] = True
        with self.assertRaisesRegex(RuntimeError, "charging"):
            verify(dict(data, power="unplugged"))

    def test_history_compares_each_filter_and_wraps_independently(self):
        def page(row, **kwargs):
            return dict(items=[{"ref": {"sessionId": "old", "recordId": row}}], total=2, version="v", **kwargs)

        def read(pages):
            stop = Mock()
            stop.is_set.side_effect = [False] * len(pages) + [True]
            client = Mock()
            client.call.side_effect = pages
            return query(client, "current", "old", stop, ["x", "y"])

        first, last = page("x", nextCursor="c"), page("y", scanComplete=True)
        pages = [first] * 3 + [last] * 3
        self.assertEqual(read([*pages, first])["scans"], [1, 1, 1])
        with self.assertRaisesRegex(RuntimeError, "history page"):
            read([*pages, last])
        with self.assertRaisesRegex(RuntimeError, "version or coverage"):
            read([first, dict(first, version="changed")])
        with self.assertRaisesRegex(RuntimeError, "short history scan"):
            read([page("x", scanComplete=True)])

    def test_port_reuse_compares_consecutive_connections_from_each_port(self):
        self.assertIsNone(port_reuses([{"offset": 0}]))
        sent = [
            {"offset": t, "port": p} for t, p in [(0, 10), (10, 20), (1600, 10), (60010, 20), (61000, 10)]
        ]
        self.assertEqual(port_reuses(sent), 2)

    def test_full_window_is_not_a_recording_loss(self):
        self.assertEqual(verify(fixture(600))["dropped"], 100)
        self.assertEqual(percentiles(range(1, 101)), [95, 99])

    def test_same_count_with_duplicate_request_is_rejected(self):
        run = fixture(2)
        run["received"][0] = run["received"][1]
        with self.assertRaisesRegex(RuntimeError, "receipt mismatch"):
            verify(run)

    def test_sender_and_archive_ids_must_be_unique(self):
        run = fixture(2)
        run["sent"][1]["id"] = run["sent"][0]["id"]
        with self.assertRaisesRegex(RuntimeError, "sender ids"):
            verify(run)
        run = fixture(2)
        run["capture"]["rows"][1]["record"] = run["capture"]["rows"][0]["record"]
        with self.assertRaisesRegex(RuntimeError, "incomplete archive"):
            verify(run)

    def test_capture_must_be_closed_without_unrequested_replays(self):
        run = fixture(1)
        run["capture"]["status"]["Active"] = True
        with self.assertRaisesRegex(RuntimeError, "incomplete archive"):
            verify(run)
        run["capture"]["status"]["Active"] = False
        run["capture"]["rows"][0]["parent"] = "unexpected"
        with self.assertRaisesRegex(RuntimeError, "unexpected replay"):
            verify(run)

    def test_unrelated_record_is_rejected_even_after_eviction(self):
        run = fixture(501)
        run["capture"]["rows"][-1]["path"] = "/v1/records_list"
        with self.assertRaisesRegex(RuntimeError, "extra, missing"):
            verify(run)

    def test_partial_updates_and_queue_pressure_are_not_silent(self):
        for key in ("QueueRefused", "Missed", "BodyMisses", "PendingBytes", "Closing"):
            run = fixture(1)
            run["capture"]["status"][key] = 1
            with self.subTest(key=key), self.assertRaisesRegex(RuntimeError, "recording losses"):
                verify(run)

    def test_history_needs_two_readers_and_matching_live_refs(self):
        run = fixture(1)
        ref = {"sessionId": "s", "recordId": "0"}
        run.update(mode="history", refs=[[ref], [ref]], clients=[{"queries": 6, "continued": 3}])
        with self.assertRaisesRegex(RuntimeError, "missing concurrent queries"):
            verify(run)
        run["clients"].append({"queries": 6, "continued": 2})
        with self.assertRaisesRegex(RuntimeError, "history continuations"):
            verify(run)
        run["clients"][1]["continued"] = 3
        verify(run)
        for reader in run["clients"]:
            reader.update(scans=[2, 2, 1], historyRows=5000)
        verify(dict(run, historyRows=5000))
        run["clients"][1]["scans"][2] = 0
        with self.assertRaisesRegex(RuntimeError, "both readers"):
            verify(dict(run, historyRows=5000))
        with self.assertRaisesRegex(RuntimeError, "incomplete client reads"):
            verify(dict(run, clientFailure="TimeoutError"))
        with self.assertRaisesRegex(RuntimeError, "interrupted client reads"):
            verify(dict(run, clients=[dict(reader, interruptions=1) for reader in run["clients"]]))
        ref["recordId"] = "stale"
        with self.assertRaisesRegex(RuntimeError, "clients disagree"):
            verify(run)

    def test_interrupted_history_read_preserves_each_cursor(self):
        stop = Mock()
        stop.is_set.side_effect = [False] * 7 + [True]
        client = Mock()
        page = {"items": [{"ref": {"sessionId": "old"}}]}
        client.call.side_effect = [dict(page, nextCursor=token) for token in ("one", "two", "three")] + [
            DeviceUnavailable("records_list"),
            page,
            page,
            page,
        ]
        stats = query(client, "current", "old", stop)
        self.assertEqual(stats, {"queries": 6, "continued": 3, "interruptions": 1})
        calls = client.call.call_args_list
        self.assertEqual(calls[3], calls[4])
        self.assertEqual([c.args[1]["cursor"] for c in calls[4:]], ["one", "two", "three"])
        self.assertTrue(all(c.args[0] == "records_list" for c in calls))

    def test_replay_shared_receipts_and_archived_approvals(self):
        run = fixture(1)
        result = run["capture"]
        result["status"].update(Count=2, Replays=1)
        result["rows"].insert(0, dict(result["rows"][0], record="1", parent="0"))
        result["live"] = result["rows"][:]
        run["received"] *= 2
        page = [{"sessionId": "s", "recordId": i} for i in ("1", "0")]
        success = {"operationId": "a", "action": "pending_resolve", "state": "succeeded", "recordId": "0"}
        replay = dict(success, operationId="c", action="records_replay", recordId="1", sourceRecordId="0")
        run.update(mode="mutate", refs=[page, page], outcomes=[success, replay])
        result["audit"] = [dict(success, peerId="pc"), dict(replay, peerId="pc")]
        verify(run)
        result["audit"][0]["peerId"] = "different"
        with self.assertRaisesRegex(RuntimeError, "phone/client disagreement"):
            verify(run)
        failed = dict(success, operationId="b", state="failed", error="revision_conflict")
        run["outcomes"] = [success, failed, replay]
        result["audit"] = [
            dict(success, client="web"),
            dict(failed, client="mcp"),
            dict(replay, client="web"),
        ]
        result["decisions"] = [
            {"op": "a", "decision": "succeeded"},
            {"op": "b", "decision": "failed"},
            {"op": "c", "decision": "executing"},
        ]
        verify(run)
        result["decisions"][1]["decision"] = "succeeded"
        with self.assertRaisesRegex(RuntimeError, "phone/client disagreement"):
            verify(run)
        result["decisions"][1]["decision"] = "failed"
        failed["error"] = result["audit"][1]["error"] = "timeout"
        with self.assertRaisesRegex(RuntimeError, "phone/client disagreement"):
            verify(run)
        failed["error"] = result["audit"][1]["error"] = "revision_conflict"
        replay["recordId"] = "other"
        with self.assertRaisesRegex(RuntimeError, "wrong replay child"):
            verify(run)
        replay["recordId"] = "1"
        failed["operationId"] = "a"
        with self.assertRaisesRegex(RuntimeError, "phone/client disagreement"):
            verify(run)
