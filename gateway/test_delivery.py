import tempfile
import unittest
from pathlib import Path

from gateway import Queue, acknowledge


class DeliveryTest(unittest.TestCase):
    def setUp(self):
        scratch = Path(__file__).parent.parent / ".local"
        scratch.mkdir(exist_ok=True)
        directory = tempfile.TemporaryDirectory(dir=scratch)
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "queue.json"
        self.queue = Queue(self.path)
        self.queue.add({"time_ms": 10})
        self.queue.add({"time_ms": 20})
        self.batch = self.queue.head(2)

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
        self.queue.add({"time_ms": 20})
        result = {"accepted": 1, "unchanged": 0, "rejected": [{"time_ms": 20, "code": "SCALE_DUPLICATE"}]}
        self.assertTrue(acknowledge(self.queue, self.batch, result))
        self.assertEqual(Queue(self.path).items, [{"time_ms": 20}])


if __name__ == "__main__":
    unittest.main()
