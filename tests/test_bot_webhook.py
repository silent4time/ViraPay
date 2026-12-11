"""2.3.0: a bot shop (virabot) uses exactly the same signed HTTPS webhook as a site shop.

`ping` and `payment` go to the shop's /hook URL, a shared card asks every owner on /inquiry first,
and no Telegram or Bale session exists any more. No network and no Android: the HTTP calls are patched.
Run:  python3 -m unittest discover -s tests -v
"""
import json, os, sys, tempfile, threading, time, unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import virapay_engine as e  # noqa: E402

PY_DIR = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python")
SITE_URL = "https://shop.example.com/wp-json/viracard/v1/hook"
BOT_URL = "https://bot.example.com/virapay/hook"
BOT2_URL = "https://bot2.example.com/virapay/hook"


class FakeActivity:
    def __init__(self, inbox):
        self.inbox = inbox
        self.logs, self.rows, self.channels = [], [], []

    def getSmsInboxJson(self): return json.dumps(self.inbox)
    def appendLog(self, m): self.logs.append(m)
    def setConnection(self, s): pass
    def setChannelConnection(self, c, s): self.channels.append((c, s))
    def recordTransactionStatus(self, bot, card, rial, sms_id, status, source="", bank="", user="", detail=""):
        self.rows.append((bot, card, rial, sms_id, status, source, bank, user, detail))


def run_loop(act, cfg, seconds=1.5):
    work = tempfile.mkdtemp()
    t = threading.Thread(target=e.start_gateway_loop, args=(act, work, json.dumps(cfg)), daemon=True)
    t.start()
    time.sleep(seconds)
    e.stop_gateway()
    t.join(5)
    return work


def sms(sid, body, sender="BankMellat", ago=3000):
    return {"id": sid, "sender": sender, "body": body, "date": int(time.time() * 1000) - ago}


CARD = {"id": "c1", "number": "6104330000001111", "sender": "mellat", "sample": "واریز +1,000"}
DEPOSIT = "واریز +2,000,000 به کارت 6104****1111 پیگیری 77881"


def shop(sid, kind, url, name, cards=None, **extra):
    row = {"id": sid, "kind": kind, "name": name, "api_url": url, "api_token": "tok-" + sid + "-0123456789abcdef",
           "cards": cards if cards is not None else [dict(CARD)]}
    row.update(extra)
    return row


class Base(unittest.TestCase):
    def setUp(self):
        e._used_sms_ids.clear()
        self.orig = (e.post_signed_json, e.post_signed_json_body, e.VITRIN_SMS_SECONDS)
        e.VITRIN_SMS_SECONDS = 0.2
        self.calls = []
        self.inquiry = {}
        self.payment = {}
        self.ping = {}

        def body_post(url, token, payload, *_a, **kw):
            self.calls.append((url, token, dict(payload)))
            if url.endswith("/inquiry"):
                answer = self.inquiry.get(url.rsplit("/", 1)[0] + "/hook", "no")
                if answer == "error":
                    return None, None, "timed out"
                return 200, {"ok": True, "v": 1, "match": answer}, None
            if payload.get("event") == "ping":
                return self.ping.get(url, (200, {"ok": True, "event": "ping", "features": ["inquiry"]}, None))
            return self.payment.get(url, (200, {"ok": True, "event": "payment", "result": "confirmed", "id_order": "a1"}, None))

        def plain_post(url, token, payload, **kw):
            status, _body, error = body_post(url, token, payload)
            return status, error

        e.post_signed_json_body = body_post
        e.post_signed_json = plain_post

    def tearDown(self):
        e.post_signed_json, e.post_signed_json_body, e.VITRIN_SMS_SECONDS = self.orig
        e._used_sms_ids.clear()

    def events(self, event, url=None):
        return [(u, p) for u, _t, p in self.calls if p.get("event") == event and (url is None or u == url)]

    def inquiries(self):
        return [(u, p) for u, _t, p in self.calls if u.endswith("/inquiry")]


class BotShopWebhook(Base):
    def test_bot_ping_and_payment_are_signed_webhook_calls_like_a_site(self):
        act = FakeActivity([sms("21", DEPOSIT)])
        run_loop(act, {"bots": [shop("bot", "kiosk", BOT_URL, "ربات فروش")]})
        pings = self.events("ping", BOT_URL)
        self.assertTrue(pings, act.logs)
        self.assertEqual(pings[0][1], {"event": "ping", "source": "virapay", "store": "ربات فروش"})
        payments = self.events("payment", BOT_URL)
        self.assertEqual(len(payments), 1, act.logs)
        body = payments[0][1]
        self.assertEqual((body["rial"], body["toman"], body["sms_id"], body["card_last4"], body["store"]),
                         (2000000, 200000, "21", "1111", "ربات فروش"))
        self.assertNotIn("6104330000001111", json.dumps(body))
        self.assertEqual(self.inquiries(), [])  # one owner: no inquiry needed
        self.assertIn("21", e._used_sms_ids)
        self.assertEqual([(r[0], r[3], r[4], r[5]) for r in act.rows], [("ربات فروش", "21", e.ST_CONFIRMED, "ربات")])
        self.assertIn(("api", "connected"), act.channels)
        self.assertTrue(any("سرور ربات" in m and "تأیید شد" in m for m in act.logs), act.logs)

    def test_bot_reply_statuses_match_the_site_rules(self):
        for result, status, consumed in (("waiting", e.ST_NO_MATCH, True), ("review", e.ST_REVIEW, True),
                                         ("duplicate", e.ST_SENT, True), ("busy", e.ST_FAILED, False)):
            with self.subTest(result=result):
                e._used_sms_ids.clear()
                self.calls.clear()
                self.payment[BOT_URL] = (200, {"ok": True, "event": "payment", "result": result}, None)
                act = FakeActivity([sms("31", DEPOSIT)])
                run_loop(act, {"bots": [shop("bot", "kiosk", BOT_URL, "ربات")]}, seconds=0.8)
                self.assertEqual(act.rows[0][4], status, act.logs)
                self.assertEqual("31" in e._used_sms_ids, consumed)

    def test_bot_rejected_token_is_not_consumed(self):
        self.payment[BOT_URL] = (401, {"ok": False, "error": "unauthorized"}, None)
        act = FakeActivity([sms("41", DEPOSIT)])
        run_loop(act, {"bots": [shop("bot", "kiosk", BOT_URL, "ربات")]}, seconds=0.8)
        self.assertNotIn("41", e._used_sms_ids)
        self.assertEqual(act.rows[0][4], e.ST_FAILED)
        self.assertIn("توکن رد شد", act.rows[0][8])


class SharedCards(Base):
    def test_card_shared_by_a_site_and_a_bot_goes_only_to_the_one_that_says_yes(self):
        self.inquiry = {SITE_URL: "no", BOT_URL: "yes"}
        act = FakeActivity([sms("51", DEPOSIT)])
        run_loop(act, {"bots": [shop("site", "vitrin", SITE_URL, "سایت"), shop("bot", "kiosk", BOT_URL, "ربات")]})
        asked = sorted(u for u, _p in self.inquiries())
        self.assertEqual(asked, sorted([SITE_URL[:-5] + "/inquiry", BOT_URL[:-5] + "/inquiry"]), act.logs)
        for _u, p in self.inquiries():
            self.assertEqual((p["event"], p["rial"], p["sms_id"]), ("inquiry", 2000000, "51"))
        self.assertEqual(len(self.events("payment", BOT_URL)), 1, act.logs)
        self.assertEqual(self.events("payment", SITE_URL), [])
        self.assertIn("51", e._used_sms_ids)
        self.assertEqual([(r[0], r[4]) for r in act.rows], [("ربات", e.ST_CONFIRMED)])

    def test_card_shared_by_two_bots(self):
        self.inquiry = {BOT_URL: "no", BOT2_URL: "yes"}
        act = FakeActivity([sms("61", DEPOSIT)])
        run_loop(act, {"bots": [shop("b1", "kiosk", BOT_URL, "ربات یک"), shop("b2", "kiosk", BOT2_URL, "ربات دو")]})
        self.assertEqual(len(self.inquiries()), 2, act.logs)
        self.assertEqual(self.events("payment", BOT_URL), [])
        self.assertEqual(len(self.events("payment", BOT2_URL)), 1, act.logs)
        self.assertEqual([(r[0], r[4]) for r in act.rows], [("ربات دو", e.ST_CONFIRMED)])

    def test_two_yes_answers_stay_in_review_on_every_owner(self):
        self.inquiry = {BOT_URL: "yes", BOT2_URL: "yes"}
        act = FakeActivity([sms("71", DEPOSIT)])
        run_loop(act, {"bots": [shop("b1", "kiosk", BOT_URL, "ربات یک"), shop("b2", "kiosk", BOT2_URL, "ربات دو")]})
        self.assertEqual(self.events("payment"), [])
        self.assertIn("71", e._used_sms_ids)
        self.assertEqual(sorted((r[0], r[4]) for r in act.rows), [("ربات دو", e.ST_REVIEW), ("ربات یک", e.ST_REVIEW)])

    def test_inquiry_timeout_is_retried_and_not_consumed(self):
        self.inquiry = {SITE_URL: "yes", BOT_URL: "error"}
        act = FakeActivity([sms("81", DEPOSIT)])
        run_loop(act, {"bots": [shop("site", "vitrin", SITE_URL, "سایت"), shop("bot", "kiosk", BOT_URL, "ربات")]}, seconds=1.0)
        self.assertEqual(self.events("payment"), [])
        self.assertNotIn("81", e._used_sms_ids)


class LegacyBotShops(Base):
    LEGACY = {"id": "old", "kind": "kiosk", "name": "ربات قدیمی", "bot_id": "123456", "username": "old_shop_bot",
              "admin": "admin_user", "bale_bot_id": "998877", "bale_username": "old_bale_bot", "prefer": "telegram",
              "detection_phrase": "آیا سند واریزی فوق مورد تایید است", "confirm_button": "تایید",
              "cards": [dict(CARD)]}

    def test_old_telegram_bale_bot_loads_and_stays_off_without_crashing(self):
        act = FakeActivity([sms("91", DEPOSIT)])
        run_loop(act, {"bots": [dict(self.LEGACY)]}, seconds=0.8)
        self.assertEqual(self.calls, [])
        self.assertNotIn("91", e._used_sms_ids)
        self.assertTrue(any("ربات «ربات قدیمی»" in m and "غیرفعال" in m for m in act.logs), act.logs)
        self.assertTrue(any("فروشگاه آماده‌ای نیست" in m for m in act.logs), act.logs)

    def test_old_bot_starts_working_once_a_webhook_is_added(self):
        legacy = dict(self.LEGACY, api_url=BOT_URL, api_token="tok-old-0123456789abcdef")
        act = FakeActivity([sms("92", DEPOSIT)])
        run_loop(act, {"bots": [legacy]})
        self.assertEqual(len(self.events("payment", BOT_URL)), 1, act.logs)
        self.assertEqual(act.rows[0][0], "ربات قدیمی")

    def test_a_disabled_legacy_bot_does_not_block_a_ready_site(self):
        act = FakeActivity([sms("93", DEPOSIT)])
        run_loop(act, {"bots": [dict(self.LEGACY), shop("site", "vitrin", SITE_URL, "سایت")]})
        # the legacy bot is not an owner, so the shared card is not shared any more
        self.assertEqual(self.inquiries(), [])
        self.assertEqual(len(self.events("payment", SITE_URL)), 1, act.logs)


class NoTelegramOrBale(Base):
    def test_engine_has_no_telegram_or_bale_code_or_imports(self):
        with open(os.path.join(PY_DIR, "virapay_engine.py"), encoding="utf-8") as f:
            src = f.read()
        for word in ("telethon", "balenova", "TelegramClient", "bale_account", "_confirm_telegram", "_confirm_bale",
                     "_approve_both", "_remember_order", "_remember_receipt", "click_approve"):
            self.assertNotIn(word, src)
        self.assertFalse(os.path.exists(os.path.join(PY_DIR, "bale_account.py")))
        for name in ("send_login_code", "verify_login_code", "check_session_status", "logout_session"):
            self.assertFalse(hasattr(e, name), name)

    def test_gateway_starts_and_delivers_without_any_session_file(self):
        self.assertNotIn("telethon", sys.modules)
        act = FakeActivity([sms("95", DEPOSIT)])
        work = run_loop(act, {"bots": [shop("bot", "kiosk", BOT_URL, "ربات")]}, seconds=1.0)
        self.assertEqual(len(self.events("payment", BOT_URL)), 1, act.logs)
        self.assertFalse([n for n in os.listdir(work) if n.endswith(".session")])
        self.assertFalse(any(c in ("telegram", "bale") for c, _s in act.channels))
        self.assertNotIn("telethon", sys.modules)


if __name__ == "__main__":
    unittest.main()
