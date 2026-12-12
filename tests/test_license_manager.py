"""Manager bot for two license orders of the same amount. No network."""
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import license_manager as lm  # noqa: E402


class FakeResponse:
    def __init__(self, status, body):
        self.status = status
        self._body = body

    def read(self, _n=None):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


class FakeWeb:
    def __init__(self):
        self.calls = []
        self.updates = []
        self.settle_status = 200

    def __call__(self, req, timeout=None):
        self.calls.append((req.full_url, req.data, req.headers.get("Authorization")))
        if req.full_url.endswith("/getUpdates"):
            body = json.dumps({"ok": True, "result": list(self.updates)}).encode()
            self.updates = []
            return FakeResponse(200, body)
        if req.full_url.endswith("/settle"):
            return FakeResponse(self.settle_status, b'{"ok":true,"result":"confirmed"}')
        return FakeResponse(200, b'{"ok":true}')


class ManagerTests(unittest.TestCase):
    def test_callback_and_settle_url(self):
        self.assertEqual(lm.callback_order("lic:" + "ab" * 8), "ab" * 8)
        self.assertIsNone(lm.callback_order("lic:short"))
        self.assertEqual(
            lm.settle_url("https://virapay.example/license/hook"),
            "https://virapay.example/license/settle",
        )
        keys = lm.review_keyboard([{"id": "ab" * 8, "months": 1, "device": "deadbeef"}])
        self.assertEqual(keys["inline_keyboard"][0][0]["callback_data"], "lic:" + "ab" * 8)
        self.assertLessEqual(len(keys["inline_keyboard"][0][0]["callback_data"]), 64)

    def test_start_then_confirm_settles_one_sms(self):
        web = FakeWeb()
        logs = []
        desk = lm.ManagerDesk(tempfile.mkdtemp(), logs.append, urlopen=web)
        order = "cd" * 8
        desk.note_review(
            "https://virapay.example/license/settle",
            "shop-token",
            {"telegram": "123:abc"},
            5_000_000,
            1_700_000_000,
            "sms-9",
            [{"id": order, "months": 1, "device": "aabbccdd"}],
        )
        self.assertTrue(any("/start" in line for line in logs))
        sent = [c for c in web.calls if c[0].endswith("/sendMessage")]
        self.assertEqual(sent, [])
        web.updates = [{"update_id": 4, "message": {"text": "/start", "chat": {"id": 77, "type": "private"}}}]
        desk.poll({"telegram": "123:abc"})
        sent = [c for c in web.calls if c[0].endswith("/sendMessage")]
        self.assertEqual(len(sent), 1)
        self.assertNotIn("shop-token", sent[0][0])
        web.updates = [{"update_id": 5, "callback_query": {"id": "q1", "data": "lic:" + order}}]
        desk.poll({"telegram": "123:abc"})
        settle = [c for c in web.calls if c[0].endswith("/settle")]
        self.assertEqual(len(settle), 1)
        self.assertEqual(settle[0][2], "Bearer shop-token")
        body = json.loads(settle[0][1].decode())
        self.assertEqual(body, {"order_id": order, "sms_id": "sms-9", "occurred_at": 1_700_000_000})


if __name__ == "__main__":
    unittest.main()
