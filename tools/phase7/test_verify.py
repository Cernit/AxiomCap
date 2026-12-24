import unittest
from unittest.mock import Mock

from run import DeviceUnavailable, query
from verify import LAB, percentiles, port_reuses, verify


def fixture(count):
    sent = [
        {"id": str(i), "path": f"/phase7/test/{i}", "code": 200, "ms": i, "offset": i * 10}
        for i in range(count)
    ]
    disk = [dict(row, record=row["id"], app=LAB, ip="10.0.2.2", parent="") for row in reversed(sent)]
    status = {
        "ID": "s",
        "Target": LAB,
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
            "guard": False,
            "live": disk[:500],
            "dropped": max(count - 500, 0),
            "samples": [dict(sample, at=0), dict(sample, at=count * 10)],
            "stop": 1,
            "seal": 2,
        },
    }


class VerificationTest(unittest.TestCase):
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

    def test_replay_requires_independent_approvals_and_one_child(self):
        run = fixture(1)
        result = run["capture"]
        result["status"].update(Count=2, Replays=1)
        result["rows"].insert(0, dict(result["rows"][0], record="1", parent="0"))
        result["live"] = result["rows"][:]
        run["received"] *= 2
        page = [{"sessionId": "s", "recordId": i} for i in ("1", "0")]
        success = {"operationId": "a", "action": "pending_resolve", "state": "succeeded", "recordId": "0"}
        failed = dict(success, operationId="b", state="failed", error="revision_conflict")
        replay = dict(success, operationId="c", action="records_replay", recordId="1", sourceRecordId="0")
        run.update(mode="mutate", refs=[page, page], outcomes=[success, failed, replay])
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
