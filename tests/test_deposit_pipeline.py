"""End-to-end run of the gateway loop's deposit pipeline with fake SMS, fake HTTP and a fake SMS sender.

No network, no Android: post_signed_json(_body) are patched, sendVp1Sms is recorded.
Run:  python3 -m unittest discover -s tests -v
"""
import json, os, sys, tempfile, threading, time, types, unittest

for name in ("telethon", "telethon.errors"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["telethon"].TelegramClient = object
sys.modules["telethon"].events = object
sys.modules["telethon.errors"].SessionPasswordNeededError = Exception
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
    t = threading.Thread(target=e.start_gateway_loop, args=(act, work, 0, "", json.dumps(cfg)), daemon=True)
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

    def bot_cfg(self):
        return {"bots": [{
            "id": "shopA", "kind": "kiosk", "name": "ربات", "username": "", "bale_username": "",
            "cards": [{"number": "6104330000001111", "sender": "mellat", "sample": "واریز +1,000"}],
            "dest": {"kind": "bot", "store": "B9QX", "secret": SECRET, "mac_len": 8,
                     "api": "https://bot.example.com/deposit_api.php", "token": TOKEN, "deliver": "https"},
        }], "app_version": "2.1.0-beta1", "channels": {"telegram": {"enabled": False}, "bale": {"enabled": False}}}

    def test_bot_deposit_mode_posts_confirm_by_deposit_only_for_the_deposit(self):
        self._patch(ping_active=True)
        act = FakeActivity(self.inbox())
        work = run_loop(act, self.bot_cfg())
        confirms = [p for u, p in self.calls if u.endswith("action=confirm_by_deposit")]
        self.assertEqual(len(confirms), 1, act.logs)
        body = confirms[0]
        self.assertEqual((body["store"], body["rial"], body["sms_id"], body["dest_last4"], body["bank"]),
                         ("B9QX", 2000000, "11", "1111", "MEL"))
        self.assertNotIn("body", json.dumps(body, ensure_ascii=False))
        self.assertNotIn("رمز", json.dumps([p for _, p in self.calls], ensure_ascii=False))
        self.assertIn("11", e._used_sms_ids)           # consumed after 2xx
        self.assertNotIn("12", e._used_sms_ids)
        self.assertEqual(act.sms, [])                    # deliver=https ⇒ no SMS
        with open(os.path.join(work, "dest_modes.json"), encoding="utf-8") as f:
            modes = json.load(f)
        self.assertEqual(modes["shopA"]["mode"], "deposit")

    def test_bot_legacy_mode_sends_nothing(self):
        self._patch(ping_active=False)
        act = FakeActivity(self.inbox())
        run_loop(act, self.bot_cfg(), seconds=1.5)
        self.assertEqual([u for u, _ in self.calls if "confirm_by_deposit" in u], [])
        self.assertNotIn("11", e._used_sms_ids)

    def test_site_vp1_only_sends_one_signed_sms(self):
        self._patch()
        act = FakeActivity(self.inbox())
        cfg = {"bots": [{
            "id": "site", "kind": "vitrin", "name": "سایت", "api_url": "https://shop.example.com/wp-json/viracard/v1/hook",
            "api_token": "secret-token-value", "sms_sender": "mellat", "sms_sample": "واریز +1,000",
            "cards": [{"number": "6104330000001111", "sender": "mellat", "sample": "واریز +1,000"}],
            "dest": {"kind": "wc", "store": "W7K2", "secret": SECRET, "mac_len": 8, "line_primary": "500012345678",
                     "deliver": "vp1", "vp1_enabled": True},
        }], "channels": {"telegram": {"enabled": False}, "bale": {"enabled": False}}}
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
