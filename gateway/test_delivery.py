import datetime as dt
import json
import tempfile
import unittest
from pathlib import Path

from gateway import Queue, acknowledge, fingerprint, handle_failure, measurement


class MeasurementTest(unittest.TestCase):
    def test_result_boundaries(self):
        path = Path(__file__).parent.parent / "tests" / "fixtures" / "gateway-measurement.json"
        item = json.loads(path.read_text("utf-8"))
        payload = bytes.fromhex(item["a7_hex"])
        args = (item["time_ms"], 175, dt.date(1990, 6, 15), 1)
        self.assertEqual(measurement(payload, *args), item)
        self.assertIsNotNone(measurement(payload[:31] + bytes(8), *args))
        for invalid in (
            payload[:10],
            payload[:30],
            payload[:31] + bytes(9),
            payload[:10] + bytes([25]) + bytes(50),
            payload[:6] + (2000).to_bytes(3, "big") + payload[9:],
            payload[:6] + (400001).to_bytes(3, "big") + payload[9:],
        ):
            with self.subTest(length=len(invalid)):
                self.assertIsNone(measurement(invalid, *args))


class DeliveryTest(unittest.TestCase):
    def setUp(self):
        scratch = Path(__file__).parent.parent / ".local"
        scratch.mkdir(exist_ok=True)
        directory = tempfile.TemporaryDirectory(dir=scratch)
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "queue.json"
        self.queue = Queue(self.path)
        seen = self.queue.enqueue({"time_ms": 10, "a7_hex": "a701"}, [])
        self.seen = self.queue.enqueue({"time_ms": 20, "a7_hex": "a702"}, seen)
        self.batch = self.queue.head(2)

    def test_failed_queue_write_does_not_suppress_retry(self):
        self.path.with_suffix(".tmp").mkdir()
        with self.assertRaises(OSError):
            self.queue.enqueue({"time_ms": 30, "a7_hex": "a703"}, self.seen)
        self.assertNotIn(fingerprint(bytes.fromhex("a703")), Queue(self.path).recover_seen())
        self.assertEqual(self.queue.items, self.batch)

    def test_interrupted_seen_write_is_recovered_before_delivery(self):
        self.path.with_name("seen.tmp").mkdir()
        item = {"time_ms": 30, "a7_hex": "a703"}
        with self.assertRaises(OSError):
            self.queue.enqueue(item, self.seen)
        self.assertEqual(self.queue.head(50), [])
        self.assertFalse(self.queue.drop_first(2))
        self.path.with_name("seen.tmp").rmdir()
        restarted = Queue(self.path)
        self.assertEqual(restarted.items, self.batch + [item])
        seen = restarted.recover_seen()
        self.assertEqual(seen, [fingerprint(bytes.fromhex(it["a7_hex"])) for it in restarted.items])
        restarted.drop_first(3)
        self.assertEqual(Queue(self.path).recover_seen(), seen)

    def test_incomplete_receipts_keep_pending_items(self):
        for result in [
            {},
            [],
            {"accepted": 2, "unchanged": 0, "rejected": None},
            {"accepted": 1, "unchanged": 0, "rejected": [{}]},
            {"accepted": 1, "unchanged": 0, "rejected": [{"time_ms": 10, "code": "UNKNOWN"}]},
            {"accepted": 1, "unchanged": 0, "rejected": []},
            {"accepted": True, "unchanged": 1, "rejected": []},
            {"accepted": -1, "unchanged": 3, "rejected": []},
            {"accepted": 1, "unchanged": 0, "rejected": [{"time_ms": 99, "code": "SCALE_DUPLICATE"}]},
        ]:
            with self.subTest(result=result):
                self.assertFalse(acknowledge(self.queue, self.batch, result))
                self.assertEqual(Queue(self.path).items, self.batch)

    def test_complete_receipt_preserves_new_arrivals(self):
        arrival = {"time_ms": 20, "a7_hex": "a704"}
        self.queue.enqueue(arrival, self.seen)
        result = {"accepted": 1, "unchanged": 0, "rejected": [{"time_ms": 20, "code": "SCALE_DUPLICATE"}]}
        self.assertTrue(acknowledge(self.queue, self.batch, result))
        self.assertEqual(Queue(self.path).items, [arrival])

    def test_late_receipt_cannot_overwrite_restarted_gateway(self):
        self.queue.close()
        restarted = Queue(self.path)
        arrival = {"time_ms": 30, "a7_hex": "a703"}
        restarted.enqueue(arrival, restarted.recover_seen())
        result = {"accepted": 2, "unchanged": 0, "rejected": []}
        self.assertFalse(acknowledge(self.queue, self.batch, result))
        self.assertEqual(self.queue.head(50), [])
        with self.assertRaises(RuntimeError):
            self.queue.enqueue(arrival, self.seen)
        self.assertEqual(Queue(self.path).items, self.batch + [arrival])

    def test_unknown_bad_request_keeps_whole_batch(self):
        self.assertIsNone(handle_failure(self.queue, self.batch, 400, {}))
        self.assertEqual(Queue(self.path).items, self.batch)

    def test_oversize_splits_odd_batch_without_removing_items(self):
        self.queue.enqueue({"time_ms": 30, "a7_hex": "a703"}, self.seen)
        batch = self.queue.head(3)
        self.assertEqual(handle_failure(self.queue, batch, 413, {"error": "payload_too_large"}), [1, 2])
        self.assertEqual(Queue(self.path).items, batch)

    def test_split_rejection_preserves_failed_item_and_delivers_neighbor(self):
        result = {"error": "invalid_payload"}
        self.assertEqual(handle_failure(self.queue, self.batch, 400, result), [1, 1])
        self.assertEqual(Queue(self.path).items, self.batch)
        self.assertEqual(handle_failure(self.queue, self.queue.head(1), 400, result), [])
        self.assertEqual(self.queue.head(1), self.batch[1:])
        receipt = {"accepted": 0, "unchanged": 1, "rejected": []}
        self.assertTrue(acknowledge(self.queue, self.queue.head(1), receipt))
        self.assertEqual(Queue(self.path).items, self.batch[:1])


if __name__ == "__main__":
    unittest.main()
