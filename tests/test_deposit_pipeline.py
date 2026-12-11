"""End-to-end run of the gateway loop's deposit pipeline with fake SMS, fake HTTP and a fake SMS sender.

No network, no Android: post_signed_json(_body) are patched, sendVp1Sms is recorded.
Run:  python3 -m unittest discover -s tests -v
"""
import json, os, sys, tempfile, threading, time, unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import virapay_engine as e  # noqa: E402
import vp1  # noqa: E402

SECRET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"
TOKEN = "vbdep_" + "a" * 32


class FakeActivity:
    def __init__(self, inbox):
        self.inbox = inbox
        self.logs, self.sms, self.tx, self.channels = [], [], [], []

    def getSmsInboxJson(self): return json.dumps(self.inbox)
    def appendLog(self, m): self.logs.append(m)
    def setConnection(self, s): pass
    def setChannelConnection(self, c, s): self.channels.append((c, s))
    def recordTransaction(self, *a, **k): self.tx.append(a)
    def sendVp1Sms(self, line, text):
        self.sms.append((line, text))
        return "ok"


def run_loop(act, cfg, seconds=2.5):
    work = tempfile.mkdtemp()
    t = threading.Thread(target=e.start_gateway_loop, args=(act, work, json.dumps(cfg)), daemon=True)
    t.start()
    time.sleep(seconds)
    e.stop_gateway()
    t.join(5)
    return work


class Pipeline(unittest.TestCase):
    def setUp(self):
        e._used_sms_ids.clear()
        self.orig = (e.post_signed_json, e.post_signed_json_body, e.VITRIN_SMS_SECONDS)
        e.VITRIN_SMS_SECONDS = 0.3
        self.calls = []

    def tearDown(self):
        e.post_signed_json, e.post_signed_json_body, e.VITRIN_SMS_SECONDS = self.orig
        e._used_sms_ids.clear()

    def _patch(self, ping_active=True, confirm_status=200):
        def body_post(url, token, payload, **kw):
            self.calls.append((url, payload))
            if url.endswith("action=ping"):
                return 200, {"ok": True, "store": "B9QX", "auto_confirm_active": ping_active,
                             "capabilities": ["confirm_by_deposit", "list_pending"]}, None
            return confirm_status, {"ok": True, "result": "confirmed", "id_order": "a1b2c3d4e5"}, None

        def plain_post(url, token, payload, **kw):
            self.calls.append((url, payload))
            return 503, None  # site down ⇒ only VP1 can deliver
        e.post_signed_json_body = body_post
        e.post_signed_json = plain_post

    def inbox(self):
        now_ms = int(time.time() * 1000)
        return [
            {"id": "11", "sender": "BankMellat", "body": "واریز +2,000,000 به کارت 6104****1111 پیگیری 77881", "date": now_ms - 5000},
            {"id": "12", "sender": "BankMellat", "body": "رمز پویا: 552211 برای خرید 9,000,000", "date": now_ms - 4000},
            {"id": "13", "sender": "BankMellat", "body": "برداشت -500,000 مانده 1,000", "date": now_ms - 3000},
        ]

    def bot_cfg(self, api_url="https://bot.example.com/virapay/hook", api_token=TOKEN):
        # A bot shop saved by 2.2.x: old Telegram fields and the old bot QR (confirm_by_deposit) destination.
        return {"bots": [{
            "id": "shopA", "kind": "kiosk", "name": "ربات", "username": "shop_bot", "bale_username": "shop_bale_bot",
            "bot_id": "12345", "admin": "admin_user", "prefer": "first",
            "detection_phrase": "آیا سند واریزی فوق مورد تایید است", "confirm_button": "تایید",
            "api_url": api_url, "api_token": api_token,
            "cards": [{"number": "6104330000001111", "sender": "mellat", "sample": "واریز +1,000"}],
            "dest": {"kind": "bot", "store": "B9QX", "secret": SECRET, "mac_len": 8,
                     "api": "https://bot.example.com/deposit_api.php", "token": TOKEN, "deliver": "https"},
        }], "app_version": "2.3.0-beta1"}

    def test_bot_uses_the_site_payment_webhook_not_confirm_by_deposit(self):
        self._patch()
        act = FakeActivity(self.inbox())
        run_loop(act, self.bot_cfg())
        self.assertEqual([u for u, _ in self.calls if "action=" in u], [], act.logs)
        payments = [(u, p) for u, p in self.calls if p.get("event") == "payment"]
        self.assertEqual(len(payments), 1, act.logs)
        url, body = payments[0]
        self.assertEqual(url, "https://bot.example.com/virapay/hook")
        self.assertEqual((body["store"], body["rial"], body["sms_id"], body["card_last4"]), ("ربات", 2000000, "11", "1111"))
        self.assertNotIn("6104330000001111", json.dumps([p for _, p in self.calls], ensure_ascii=False))
        self.assertNotIn("رمز", json.dumps([p for _, p in self.calls], ensure_ascii=False))
        self.assertIn("11", e._used_sms_ids)           # consumed after the 2xx reply
        self.assertNotIn("12", e._used_sms_ids)
        self.assertEqual(act.sms, [])                    # the old bot QR never sends VP1
        self.assertTrue(any("مقصد QR قدیمی ربات" in m for m in act.logs), act.logs)

    def test_bot_without_webhook_sends_nothing_and_says_why(self):
        self._patch()
        act = FakeActivity(self.inbox())
        run_loop(act, self.bot_cfg(api_url="", api_token=""), seconds=1.0)
        self.assertEqual(self.calls, [])
        self.assertNotIn("11", e._used_sms_ids)
        self.assertTrue(any("غیرفعال" in m for m in act.logs), act.logs)

    def test_site_vp1_only_sends_one_signed_sms(self):
        self._patch()
        act = FakeActivity(self.inbox())
        cfg = {"bots": [{
            "id": "site", "kind": "vitrin", "name": "سایت", "api_url": "https://shop.example.com/wp-json/viracard/v1/hook",
            "api_token": "secret-token-value", "sms_sender": "mellat", "sms_sample": "واریز +1,000",
            "cards": [{"number": "6104330000001111", "sender": "mellat", "sample": "واریز +1,000"}],
            "dest": {"kind": "wc", "store": "W7K2", "secret": SECRET, "mac_len": 8, "line_primary": "500012345678",
                     "deliver": "vp1", "vp1_enabled": True},
        }]}
        run_loop(act, cfg, seconds=2.0)
        self.assertEqual(len(act.sms), 1, act.logs)
        line, text = act.sms[0]
        self.assertEqual(line, "500012345678")
        p = vp1.parse(text)
        self.assertEqual((p["store"], p["rial"], p["bank"], p["last4"]), ("W7K2", 2000000, "MEL", "1111"))
        self.assertEqual(vp1.mac(SECRET, "W7K2", p["rial"], p["ts"], "MEL", "1111", p["nonce"]), p["mac"])
        self.assertIn("11", e._used_sms_ids)
        # the site answered 503, so no HTTPS payment was needed for deliver=vp1
        self.assertEqual([u for u, pl in self.calls if pl.get("event") == "payment"], [])


if __name__ == "__main__":
    unittest.main()
