"""Run:  python3 -m unittest discover -s tests -v   (no Android or Telegram needed)"""
import json, os, sys, tempfile, time, types, unittest, urllib.error

# stub telethon so the engine module can be imported on a normal PC
for name in ("telethon", "telethon.errors"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["telethon"].TelegramClient = object
sys.modules["telethon"].events = object
sys.modules["telethon.errors"].SessionPasswordNeededError = Exception
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import virapay_engine as e  # noqa: E402


class FakeActivity:
    def __init__(self, sms): self.sms = sms
    def getSmsInboxJson(self): return json.dumps(self.sms)


def sms(body, sender="Resalat", sid="1", age_min=1):
    return {"id": sid, "sender": sender, "body": body, "date": int(time.time() * 1000) - age_min * 60000}


class AmountRules(unittest.TestCase):
    def test_plus_style(self):
        rule = e.build_rule("واریز +5,000,000 مانده 12,000,000")
        self.assertTrue(rule["plus"])
        self.assertTrue(e.amount_matches("+5,000,000", 5000000, rule))
        self.assertTrue(e.amount_matches("+5000000", 5000000, rule))
        self.assertTrue(e.amount_matches("واریز +۵٬۰۰۰٬۰۰۰", 5000000, rule))

    def test_prefix_bug(self):
        rule = e.build_rule("+1,000")
        self.assertFalse(e.amount_matches("+5,000,000", 5000, rule))
        self.assertFalse(e.amount_matches("+15,000", 5000, rule))
        self.assertFalse(e.amount_matches("+5,0001", 5000, rule))

    def test_withdrawal_rejected(self):
        rule = e.build_rule("+1,000")
        self.assertFalse(e.amount_matches("برداشت -5,000,000", 5000000, rule))

    def test_word_style_without_plus(self):
        rule = e.build_rule("مبلغ 2,000,000 ریال به حساب شما واریز شد")
        self.assertEqual(rule, {"plus": False, "word": "واریز"})
        self.assertTrue(e.amount_matches("2,500,000 ریال واریز شد", 2500000, rule))
        self.assertFalse(e.amount_matches("2,500,000 ریال برداشت شد", 2500000, rule))
        self.assertFalse(e.amount_matches("-2,500,000 ریال واریز", 2500000, rule))
        self.assertFalse(e.amount_matches("12,500,000 ریال واریز", 2500000, rule))
        self.assertFalse(e.amount_matches("2,500,000 ریال", 2500000, rule))  # no deposit word

    def test_no_signal_sample(self):
        rule = e.build_rule("something")
        self.assertTrue(e.amount_matches("5,000 rial", 5000, rule))
        self.assertFalse(e.amount_matches("-5,000 rial", 5000, rule))


class SmsMatching(unittest.TestCase):
    def setUp(self):
        e._used_sms_ids.clear()
        self.tmp = tempfile.mkdtemp()

    def test_sender_must_match(self):
        act = FakeActivity([sms("+5,000,000", sender="Mellat")])
        self.assertFalse(e.check_bank_sms(act, 5000000, "Resalat")[0])
        self.assertTrue(e.check_bank_sms(act, 5000000, "Mellat")[0])

    def test_empty_sender_never_matches(self):
        act = FakeActivity([sms("+5,000,000")])
        self.assertFalse(e.check_bank_sms(act, 5000000, "")[0])

    def test_old_sms_ignored(self):
        act = FakeActivity([sms("+5,000,000", age_min=45)])
        self.assertFalse(e.check_bank_sms(act, 5000000, "Resalat")[0])

    def test_sms_used_once_and_persisted(self):
        act = FakeActivity([sms("+5,000,000", sid="77")])
        self.assertTrue(e.check_bank_sms(act, 5000000, "Resalat", None, self.tmp)[0])
        self.assertFalse(e.check_bank_sms(act, 5000000, "Resalat", None, self.tmp)[0])
        e._used_sms_ids.clear()          # simulate a service restart
        e._load_used(self.tmp)
        self.assertFalse(e.check_bank_sms(act, 5000000, "Resalat", None, self.tmp)[0])

    def test_two_cards_two_banks(self):
        """A bot with two cards: the SMS decides which card was paid."""
        cards = [
            {"number": "6037000000001111", "sender": "Resalat", "rule": e.build_rule("+1,000")},
            {"number": "6219000000002222", "sender": "Saman", "rule": e.build_rule("واریز 1,000 ریال")},
        ]
        act = FakeActivity([sms("2,500,000 ریال واریز شد", sender="Saman")])
        hit = [c["number"] for c in cards if e.check_bank_sms(act, 2500000, c["sender"], c["rule"])[0]]
        self.assertEqual(hit, ["6219000000002222"])


class ChannelOrLogic(unittest.TestCase):
    def test_either_channel_approves(self):
        self.assertTrue(e.combine_channel_approvals([
            {"channel": "telegram", "configured": True, "reachable": False, "approved": False},
            {"channel": "bale", "configured": True, "reachable": True, "approved": True},
        ]))
        self.assertTrue(e.combine_channel_approvals([
            {"channel": "telegram", "configured": True, "reachable": True, "approved": True},
            {"channel": "bale", "configured": True, "reachable": False, "approved": False},
        ]))

    def test_unconfigured_does_not_block(self):
        self.assertTrue(e.combine_channel_approvals([
            {"channel": "telegram", "configured": False, "reachable": False, "approved": False},
            {"channel": "bale", "configured": True, "reachable": True, "approved": True},
        ]))
        self.assertFalse(e.combine_channel_approvals([
            {"channel": "telegram", "configured": False, "reachable": False, "approved": False},
            {"channel": "bale", "configured": False, "reachable": False, "approved": False},
        ]))

    def test_unreachable_does_not_veto(self):
        self.assertFalse(e.combine_channel_approvals([
            {"channel": "telegram", "configured": True, "reachable": False, "approved": False},
            {"channel": "bale", "configured": True, "reachable": True, "approved": False, "pending": True},
        ]))
        self.assertTrue(e.channel_still_pending([
            {"channel": "telegram", "configured": True, "reachable": False, "approved": False},
            {"channel": "bale", "configured": True, "reachable": True, "approved": False, "pending": True},
        ]))

    def test_both_fail(self):
        self.assertFalse(e.combine_channel_approvals([
            {"channel": "telegram", "configured": True, "reachable": True, "approved": False},
            {"channel": "bale", "configured": True, "reachable": True, "approved": False},
        ]))


class BaleParsing(unittest.TestCase):
    def test_parse_message_and_callback(self):
        view = e.parse_bale_update({
            "update_id": 3,
            "message": {
                "message_id": 9,
                "from": {"id": 50, "username": "ShopBot"},
                "chat": {"id": 77},
                "text": "آیا سند واریزی فوق مورد تایید است",
                "reply_markup": {"inline_keyboard": [[{"text": "تایید", "callback_data": "ok"}]]},
            },
        })
        self.assertEqual(view["chat_id"], "77")
        self.assertEqual(view["username"], "ShopBot")
        self.assertEqual(view["approve_label"], "تایید")
        self.assertTrue(e.is_confirm_text(view["text"]))

        cb = e.parse_bale_update({
            "update_id": 4,
            "callback_query": {
                "id": "abc",
                "data": "تایید واریز",
                "from": {"id": 1, "username": "admin"},
                "message": {"message_id": 9, "chat": {"id": -100}, "text": "سفارش"},
            },
        })
        self.assertEqual(cb["callback_id"], "abc")
        self.assertIn("تایید واریز", cb["text"])
        self.assertEqual(cb["chat_id"], "-100")

    def test_chat_filter_and_bot_match(self):
        self.assertTrue(e.same_chat("-100", "-100"))
        self.assertTrue(e.same_chat("@Shop", "shop"))
        self.assertFalse(e.same_chat("1", "2"))
        bots = {
            "shopbot": {"id": "b1", "bot_id": "50", "username": "shopbot"},
            "other": {"id": "b2", "bot_id": "9", "username": "other"},
        }
        self.assertEqual(e.match_bot(bots, "ShopBot", "", "")["id"], "b1")
        self.assertEqual(e.match_bot(bots, "", "9", "")["id"], "b2")
        self.assertEqual(e.match_bot(bots, "", "", "see @other")["id"], "b2")
        self.assertIsNone(e.match_bot(bots, "nope", "3", "hello"))

    def test_order_text(self):
        self.assertTrue(e.is_order_text("سفارش جدید\nمبلغ 12,000 تومان"))
        self.assertFalse(e.is_order_text("سلام"))
        self.assertEqual(e._extract_order_rial("به مبلغ 12,000 تومان"), 120000)


SAMPLE_PAYMENT = """⭕ یک پرداخت جدید انجام شده است .
⭕⭕⭕⭕⭕
خرید سرویس جدید
نام کاربری سرویس : pasha_17_6467889
نام محصول : پاشا 20 گیگ زمان نامحدود (200 هزارتومان)
حجم محصول : 20 گیگ
زمان محصول : 0 روز
👤 نام اکانت کاربر : nasr
👤 شناسه کاربر: 9001489402061
💸 موجودی فعلی کاربر : 0 تومان
🛒 کد پیگیری پرداخت: a3a2d62af6
⚜️ نام کاربری: @carunit2
💸 مبلغ پرداختی: 200,000 تومان

✍️ در صورت درست بودن رسید پرداخت را تایید نمایید."""


class PaymentMessage(unittest.TestCase):
    def test_exact_admin_message(self):
        self.assertTrue(e.is_payment_notice(SAMPLE_PAYMENT))
        self.assertEqual(e.parse_paid_rial(SAMPLE_PAYMENT), 2_000_000)
        self.assertEqual(e.extract_tracking_code(SAMPLE_PAYMENT), "a3a2d62af6")
        self.assertEqual(e.dedupe_key(SAMPLE_PAYMENT, 2_000_000), "track:a3a2d62af6")

    def test_balance_and_product_price_are_ignored(self):
        only_balance = "موجودی فعلی کاربر : 0 تومان\nنام محصول : پاشا (200 هزارتومان)"
        self.assertIsNone(e.parse_paid_rial(only_balance))
        self.assertFalse(e.is_payment_notice("سلام، موجودی فعلی کاربر : 0 تومان"))

    def test_persian_digits_and_separator(self):
        text = "یک پرداخت جدید انجام شده است\nکد پیگیری پرداخت: a3a2d62af6\nمبلغ پرداختی: ۲۰۰٬۰۰۰ تومان"
        self.assertEqual(e.parse_paid_rial(text), 2_000_000)
        self.assertEqual(e.extract_tracking_code(text), "a3a2d62af6")

    def test_approve_button_is_exact(self):
        self.assertTrue(e.button_is_approve("✅ تایید پرداخت"))
        self.assertTrue(e.button_is_approve("تایید پرداخت", "تایید پرداخت"))
        self.assertFalse(e.button_is_approve("❌ رد پرداخت"))
        self.assertFalse(e.button_is_approve("⭕ بلاک کردن کاربر"))
        self.assertFalse(e.button_is_approve("⭕ اضافه کردن دستی موجودی"))
        self.assertFalse(e.button_is_approve("✅ تایید"))

    def test_custom_trigger(self):
        self.assertFalse(e.is_payment_notice("سفارش جدید 10 تومان", ["یک پرداخت جدید انجام شده است"]))
        self.assertTrue(e.is_payment_notice(SAMPLE_PAYMENT, ["خرید سرویس جدید"]))

    def test_photo_window(self):
        self.assertEqual(e.bind_receipt_photo(10, 20), "before")
        self.assertEqual(e.bind_receipt_photo(30, 20), "after")
        self.assertIsNone(e.bind_receipt_photo(0, 200))
        self.assertIsNone(e.bind_receipt_photo(None, 20))


class TrackingDedupe(unittest.TestCase):
    def test_tracking_code_preferred(self):
        text = "سفارش جدید\nمبلغ 12,000 تومان\nکد پیگیری پرداخت: AB12-99"
        self.assertEqual(e.extract_tracking_code(text), "AB12-99")
        self.assertEqual(e.dedupe_key(text, 120000), "track:AB12-99")

    def test_amount_fallback_bucket(self):
        self.assertIsNone(e.extract_tracking_code("سلام"))
        self.assertEqual(e.dedupe_key("مبلغ 1000 ریال", 1000, now=6000), "amt:1000:10")

    def test_ledger_approves_once(self):
        tmp = tempfile.mkdtemp()
        ledger = e.ApprovalLedger(tmp)
        self.assertTrue(ledger.begin("track:1", "telegram"))
        self.assertFalse(ledger.begin("track:1", "bale"))
        ledger.finish("track:1")
        again = e.ApprovalLedger(tmp)
        self.assertEqual(again.status("track:1"), "done")
        self.assertFalse(again.begin("track:1", "bale"))

    def test_pending_lock_does_not_survive_restart(self):
        tmp = tempfile.mkdtemp()
        ledger = e.ApprovalLedger(tmp)
        self.assertTrue(ledger.begin("track:2", "bale"))
        restarted = e.ApprovalLedger(tmp)
        self.assertTrue(restarted.begin("track:2", "telegram"))

    def test_inline_button_walk(self):
        raw = {"message": {"template_message": {"inline_keyboard_markup": {
            "list_of_inline_list": [[{"text": "تایید", "callback_data": {"value": "ok-1"}}]]
        }}}}
        self.assertEqual(list(e.iter_inline_buttons(raw)), [("تایید", "ok-1")])


class BaleClientTests(unittest.TestCase):
    def test_failover_when_primary_unreachable(self):
        calls = []

        def urlopen(req, timeout=0):
            calls.append(req.full_url)
            if "tapi.bale.ai" in req.full_url:
                raise urllib.error.URLError("down")
            return _Resp('{"ok": true, "result": {"id": 7, "username": "vpbot"}}')

        client = e.BaleClient("TOKEN", urlopen=urlopen)
        me = client.call("getMe")
        self.assertEqual(me["username"], "vpbot")
        self.assertTrue(calls[0].startswith("https://tapi.bale.ai/botTOKEN/"))
        self.assertNotIn("/bot/TOKEN", calls[0])
        self.assertTrue(any("api.bale.ai" in u for u in calls))
        # next call stays on the host that worked
        calls.clear()
        client.call("getMe")
        self.assertTrue(calls and calls[0].startswith("https://api.bale.ai/"))

    def test_api_error_does_not_look_like_success(self):
        def urlopen(req, timeout=0):
            raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", hdrs=None, fp=_Body(b'{"ok": false, "description": "Token not found"}'))

        client = e.BaleClient("bad", urlopen=urlopen)
        with self.assertRaises(e.BaleApiError):
            client.call("getMe")

    def test_approve_uses_button_label(self):
        sent = []

        class C:
            configured = True

            def call(self, method, params=None, timeout=20):
                sent.append((method, params))
                return True

        e._bale_send_approval(C(), {
            "chat_id": "-42",
            "message_id": 3,
            "callback_id": "c1",
            "approve_label": "تایید",
        })
        methods = [m for m, _ in sent]
        self.assertIn("answerCallbackQuery", methods)
        self.assertIn("sendMessage", methods)
        msg = [p for m, p in sent if m == "sendMessage"][0]
        self.assertEqual(msg["chat_id"], -42)
        self.assertEqual(msg["text"], "تایید")
        self.assertEqual(msg["reply_to_message_id"], 3)


class VitrinKeepalive(unittest.TestCase):
    def test_interval_is_three_minutes(self):
        self.assertEqual(e.health_interval_seconds(), 180)
        self.assertEqual(e.VITRIN_SMS_SECONDS, 15)

    def test_classify_http_health(self):
        self.assertEqual(e.classify_http_health(200), "connected")
        self.assertEqual(e.classify_http_health(204), "connected")
        self.assertEqual(e.classify_http_health(401), "auth")
        self.assertEqual(e.classify_http_health(403), "auth")
        self.assertEqual(e.classify_http_health(500), "down")
        self.assertEqual(e.classify_http_health(None, "timed out"), "down")
        self.assertEqual(e.classify_http_health(200, "boom"), "down")

    def test_safe_vitrin_url(self):
        self.assertEqual(e.safe_vitrin_url("  https://shop.example/hook  "), "https://shop.example/hook")
        self.assertIsNone(e.safe_vitrin_url("http://shop.example/hook"))
        self.assertIsNone(e.safe_vitrin_url("https://user:pass@shop.example/hook"))
        self.assertIsNone(e.safe_vitrin_url("https://user@shop.example/hook"))
        self.assertIsNone(e.safe_vitrin_url(""))
        self.assertIsNone(e.safe_vitrin_url("not a url"))

    def test_payloads_hide_sms_body_and_full_card(self):
        ping = e.vitrin_ping_payload("فروش")
        self.assertEqual(ping, {"event": "ping", "source": "virapay", "store": "فروش"})
        pay = e.vitrin_payment_payload("فروش", 2_000_000, 99, "Resalat", "1111")
        self.assertEqual(set(pay), {"event", "source", "store", "rial", "toman", "sms_id", "sender", "card_last4"})
        self.assertEqual(pay["event"], "payment")
        self.assertEqual(pay["rial"], 2_000_000)
        self.assertEqual(pay["toman"], 200_000)
        self.assertEqual(pay["sms_id"], "99")
        self.assertEqual(pay["card_last4"], "1111")

    def test_post_signed_json(self):
        status, err = e.post_signed_json("http://shop.example/hook", "tok", {"a": 1})
        self.assertEqual((status, err), (None, "bad_url"))
        status, err = e.post_signed_json("https://user:secret@shop.example/hook", "tok", {"a": 1})
        self.assertEqual(err, "bad_url")
        status, err = e.post_signed_json("https://shop.example/hook", "  ", {"a": 1})
        self.assertEqual(err, "no_token")

        def down(*_a, **_k):
            raise urllib.error.URLError("down")

        status, err = e.post_signed_json("https://shop.example/hook", "tok", {"a": 1}, urlopen=down)
        self.assertIsNone(status)
        self.assertIn("down", err)

        class Resp:
            status = 200

            def __enter__(self):
                return self

            def __exit__(self, *_a):
                return False

        def ok(req, timeout=15):
            self.assertEqual(req.get_header("Authorization"), "Bearer tok")
            self.assertIn(b'"event": "ping"', req.data)
            return Resp()

        status, err = e.post_signed_json(
            "https://shop.example/hook", "tok", {"event": "ping"}, urlopen=ok
        )
        self.assertEqual((status, err), (200, None))

        def denied(req, timeout=15):
            raise urllib.error.HTTPError(req.full_url, 401, "no", hdrs=None, fp=None)

        status, err = e.post_signed_json("https://shop.example/hook", "tok", {}, urlopen=denied)
        self.assertEqual((status, err), (401, None))
        self.assertEqual(e.classify_http_health(status, err), "auth")

    def test_signature_covers_the_raw_body(self):
        seen = {}

        class Resp:
            status = 204

            def __enter__(self):
                return self

            def __exit__(self, *_a):
                return False

        def grab(req, timeout=15):
            seen["items"] = list(req.header_items())
            seen["data"] = req.data
            return Resp()

        body = {"event": "ping", "source": "virapay", "store": "فروش"}
        status, err = e.post_signed_json(
            "https://shop.example/hook",
            "secret-token-value",
            body,
            urlopen=grab,
            now=1700000000,
            event_id="abc123def4567890",
        )
        self.assertEqual((status, err), (204, None))
        headers = {name.lower(): value for name, value in seen["items"]}
        raw = seen["data"]
        self.assertEqual(headers["x-virapay-timestamp"], "1700000000")
        self.assertEqual(headers["x-virapay-id"], "abc123def4567890")
        self.assertEqual(headers["authorization"], "Bearer secret-token-value")
        self.assertEqual(
            headers["x-virapay-signature"],
            e.virapay_sign("secret-token-value", "1700000000", "abc123def4567890", raw),
        )
        self.assertNotIn(b"secret-token-value", raw)

    def test_sms_tracking_and_masked_card(self):
        text = "واریز به کارت 6037****7890 مبلغ +1,500,000 شماره پیگیری: 458219"
        self.assertEqual(e.extract_sms_tracking(text), "458219")
        self.assertEqual(e.extract_card_last4s(text), ["7890"])
        sms_last4, payer = e.classify_sms_cards(["7890", "1111"], "7890")
        self.assertEqual((sms_last4, payer), ("7890", "1111"))
        sms_last4, payer = e.classify_sms_cards(["4321"], "7890")
        self.assertEqual((sms_last4, payer), ("", "4321"))
        sms_last4, payer = e.classify_sms_cards(["4321"], "")
        self.assertEqual((sms_last4, payer), ("", "4321"))
        pay = e.vitrin_payment_payload(
            "فروش", 1_500_000, "5", "Resalat", "7890",
            occurred_at=1700000000, tracking="458219", sms_card_last4="7890", payer_last4="1111",
        )
        self.assertEqual(pay["occurred_at"], 1700000000)
        self.assertEqual(pay["tracking"], "458219")
        self.assertNotIn("body", pay)
        self.assertNotIn("6037997512345670", json.dumps(pay))

    def test_extract_deposit_rial(self):
        plus = e.build_rule("+1,000")
        self.assertEqual(e.extract_deposit_rial("واریز +5,000,000 مانده 12", plus), 5_000_000)
        self.assertNotEqual(e.extract_deposit_rial("+5,000,000", plus), 5_000)
        self.assertIsNone(e.extract_deposit_rial("برداشت -5,000,000", plus))
        word = {"plus": False, "word": "واریز"}
        self.assertEqual(e.extract_deposit_rial("2,500,000 ریال واریز شد", word), 2_500_000)
        self.assertIsNone(e.extract_deposit_rial("2,500,000 ریال برداشت شد", word))
        self.assertIsNone(e.extract_deposit_rial("-2,500,000 واریز", word))
        self.assertIsNone(e.extract_deposit_rial("2,500,000 ریال", word))

    def test_fresh_deposits_sender_and_used_once(self):
        e._used_sms_ids.clear()
        act = FakeActivity([
            sms("+5,000,000", sender="Mellat", sid="1"),
            sms("+5,000,000", sender="Resalat", sid="2"),
            sms("+5,000,000", sender="Resalat", sid="3", age_min=45),
        ])
        rule = e.build_rule("+1,000")
        rows = e.fresh_deposits(act, "Resalat", rule)
        self.assertEqual([(r["sms_id"], r["rial"]) for r in rows], [("2", 5_000_000)])
        self.assertNotIn("body", rows[0])
        self.assertEqual(e.fresh_deposits(act, "", rule), [])
        e.consume_sms(None, "2")
        self.assertEqual(e.fresh_deposits(act, "Resalat", rule), [])

    def test_open_orders_filter_the_bank_sms(self):
        body = json.dumps({"ok": True, "event": "orders", "orders": [{"id": 7, "amount": 400000, "rial": 4000000}]})
        orders = e.parse_orders_body(200, body)
        self.assertEqual(e.order_amounts(orders), {400000, 4000000})
        kept = e.deposits_for_orders(
            [{"rial": 4000000, "sms_id": "1"}, {"rial": 9000, "sms_id": "2"}],
            orders,
        )
        self.assertEqual([row["sms_id"] for row in kept], ["1"])
        self.assertIsNone(e.parse_orders_body(404, body))
        self.assertEqual(e.deposits_for_orders([{"rial": 4000000}], []), [])


class MehrIranTrailingPlus(unittest.TestCase):
    """Bank Mehr compact SMS: amount with a trailing + on its own line, date on the next.

    The plus-rule regex used to read `+\n1405` (the Jalali year) as 1,405 rial.
    """
    MASKED = "4047xxxxxxxxxx2001\n500,000+\n1405/9/14-16:03\nمانده:924,473"
    NUMERIC = "4047123456782001\n500,000+\n1405/9/14-16:03\nمانده:924,473"
    PERSIAN = "4047xxxxxxxxxx2001\n۵۰۰٬۰۰۰+\n۱۴۰۵/۹/۱۴-۱۶:۰۳\nمانده:۹۲۴٬۴۷۳"
    WITHDRAW = "4047xxxxxxxxxx2001\n500,000-\n1405/9/14-16:03\nمانده:924,473"
    PLUS = e.build_rule("+1,000")
    WORD = e.build_rule("مبلغ 2,000,000 ریال به حساب شما واریز شد")
    EMPTY = e.build_rule("something")

    def test_build_rule_learns_trailing_plus_from_this_sms(self):
        self.assertEqual(e.build_rule(self.MASKED), {"plus": True, "word": None})
        self.assertEqual(e.build_rule(self.PERSIAN), {"plus": True, "word": None})
        self.assertTrue(e.build_rule("+1,000")["plus"])
        self.assertEqual(e.build_rule("مبلغ 2,000,000 ریال به حساب شما واریز شد"),
                         {"plus": False, "word": "واریز"})

    def test_exact_sms_is_500000_on_every_learned_path(self):
        for body in (self.MASKED, self.NUMERIC, self.PERSIAN):
            for rule in (self.PLUS, self.WORD, self.EMPTY):
                with self.subTest(body=body[:20], plus=rule.get("plus"), word=rule.get("word")):
                    self.assertEqual(e.extract_deposit_rial(body, rule), 500_000)
                    self.assertTrue(e.amount_matches(body, 500_000, rule))
                    self.assertFalse(e.amount_matches(body, 1405, rule))
                    self.assertFalse(e.amount_matches(body, 924473, rule))

    def test_trailing_minus_is_not_a_deposit(self):
        for rule in (self.PLUS, self.WORD, self.EMPTY):
            self.assertIsNone(e.extract_deposit_rial(self.WITHDRAW, rule))
            self.assertFalse(e.amount_matches(self.WITHDRAW, 500_000, rule))

    def test_fresh_deposits_forwards_500000_not_1405(self):
        e._used_sms_ids.clear()
        act = FakeActivity([sms(self.MASKED, sender="MehrIran", sid="m1")])
        rows = e.fresh_deposits(act, "Mehr", self.PLUS)
        self.assertEqual([(r["sms_id"], r["rial"]) for r in rows], [("m1", 500_000)])
        self.assertNotIn("body", rows[0])


class BankFormatRegression(unittest.TestCase):
    """Existing repo samples and common Iranian bank layouts, with date and balance present."""
    PLUS = e.build_rule("+1,000")
    WORD = {"plus": False, "word": "واریز"}
    EMPTY = {"plus": False, "word": None}

    CASES = [
        ("mellat leading plus", "واریز +2,000,000 به کارت 6104****1111\n1405/9/14-16:03\nمانده 12,000,000", "PLUS", 2_000_000),
        ("melli word", "مبلغ 2,500,000 ریال به حساب شما واریز شد\nمانده 9,000,000\n1405/09/14", "WORD", 2_500_000),
        ("mablagh colon", "مبلغ: 1,500,000 ریال واریز شد مانده: 4,000,000", "WORD", 1_500_000),
        ("saderat leading plus and date dash", "واریز +3,000,000\n1405-09-14 16:03\nموجودی 8,000,000", "PLUS", 3_000_000),
        ("tejarat persian plus", "واریز +۲٬۰۰۰٬۰۰۰ مانده ۹٬۰۰۰٬۰۰۰", "PLUS", 2_000_000),
        ("masked card plus", "واریز به کارت 6037****7890 مبلغ +1,500,000 شماره پیگیری: 458219", "PLUS", 1_500_000),
        ("account then plus line", "حساب 1234567\n+5,000,000\nمانده 12,000,000", "PLUS", 5_000_000),
        ("sepah word with time", "2,500,000 ریال واریز شد 16:03 مانده 1,000,000", "WORD", 2_500_000),
        ("pasargad leading plus", "+750,000 ریال واریز\nمانده:924,473\n1405/9/14", "PLUS", 750_000),
        ("saman word", "ایداع 4,000,000 ریال به حساب\nمانده 10,000,000", "EMPTY", 4_000_000),
        ("resalat plus no comma wrap", "واریز +1500000 مانده 2000000 تاریخ 1405/9/14", "PLUS", 1_500_000),
    ]

    def test_common_formats(self):
        rules = {"PLUS": self.PLUS, "WORD": self.WORD, "EMPTY": e.build_rule("ایداع 1,000 ریال")}
        # saman case uses EMPTY key but should use a rule learned from ایداع, i.e. word=ایداع
        for name, body, rule_key, rial in self.CASES:
            rule = rules[rule_key] if rule_key != "EMPTY" else rules["EMPTY"]
            if name.startswith("saman"):
                rule = e.build_rule("ایداع 1,000 ریال")
            with self.subTest(name):
                self.assertEqual(e.extract_deposit_rial(body, rule), rial, body)
                self.assertTrue(e.amount_matches(body, rial, rule))

    def test_prefix_and_withdrawal_still_hold(self):
        plus = self.PLUS
        self.assertNotEqual(e.extract_deposit_rial("+5,000,000", plus), 5_000)
        self.assertIsNone(e.extract_deposit_rial("برداشت -5,000,000 مانده 1,000", plus))
        self.assertIsNone(e.extract_deposit_rial("2,500,000 ریال برداشت شد", self.WORD))
        self.assertIsNone(e.extract_deposit_rial("-2,500,000 واریز", self.WORD))
        self.assertIsNone(e.extract_deposit_rial("2,500,000 ریال", self.WORD))



class _Body:
    def __init__(self, data):
        self._data = data

    def read(self):
        return self._data


class _Resp:
    def __init__(self, text):
        self._text = text.encode()

    def read(self):
        return self._text

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


SILENTPING_ASK = "درخواست تمدید حساب کاربری\nکاربر «Baharnikinila@» به مبلغ «270,000 تومان»"
SILENTPING_CONFIRM = "آیا سند واریزی فوق مورد تایید است:"
ETESALAT_NOTICE = """خرید سرویس جدید
کد پیگیری پرداخت: 1e84ce244e
مبلغ پرداختی: 300,000 تومان"""


class ReceiptAmount(unittest.TestCase):
    def test_silentping_phrase_has_no_paid_line(self):
        phrase = ["آیا سند واریزی فوق مورد تایید است:"]
        self.assertTrue(e.is_payment_notice(SILENTPING_CONFIRM, phrase))
        self.assertIsNone(e.parse_paid_rial(SILENTPING_CONFIRM))
        self.assertIsNone(e.extract_tracking_code(SILENTPING_CONFIRM))
        self.assertFalse(e.is_payment_notice(SILENTPING_ASK, phrase))
        self.assertEqual(e.receipt_ocr.extract_stated_rial(SILENTPING_ASK), 2_700_000)

    def test_etesalat_text_amount_unchanged(self):
        self.assertTrue(e.is_payment_notice(ETESALAT_NOTICE))
        self.assertEqual(e.parse_paid_rial(ETESALAT_NOTICE), 3_000_000)
        self.assertEqual(e.extract_tracking_code(ETESALAT_NOTICE), "1e84ce244e")
        self.assertEqual(e.notice_key(ETESALAT_NOTICE, 3_000_000, message_id=9, shop_id="s"), "track:1e84ce244e")

    def test_ocr_plus_rial_matches_stated_toman(self):
        ocr = "انتقال موفق\n+2,700,000\nمانده: 9,000,000 ریال"
        rial, note = e.receipt_ocr.resolve_receipt_amount(ocr, SILENTPING_ASK)
        self.assertEqual(rial, 2_700_000)
        self.assertIn("270,000", note)
        self.assertNotIn("9,000,000", note)

    def test_ocr_toman_line_and_persian_digits(self):
        ocr = "مبلغ\n۲۷۰,۰۰۰\nتومان"
        rial, _note = e.receipt_ocr.resolve_receipt_amount(ocr, None)
        self.assertEqual(rial, 2_700_000)

    def test_ocr_disagreement_does_not_confirm(self):
        ocr = "مبلغ: 3,000,000 ریال"
        rial, note = e.receipt_ocr.resolve_receipt_amount(ocr, SILENTPING_ASK)
        self.assertIsNone(rial)
        self.assertIn("یکی نیست", note)

    def test_ocr_empty_or_unitless_does_not_invent(self):
        rial, note = e.receipt_ocr.resolve_receipt_amount("", None)
        self.assertIsNone(rial)
        self.assertIn("خوانده نشد", note)
        rial, note = e.receipt_ocr.resolve_receipt_amount("270000", None)
        self.assertIsNone(rial)
        self.assertIn("واحد", note)
        rial, note = e.receipt_ocr.resolve_receipt_amount("||||", None)
        self.assertIsNone(rial)
        self.assertIn("پیدا نشد", note)

    def test_two_amounts_do_not_confirm(self):
        ocr = "مبلغ: 2,700,000 ریال\nمبلغ: 3,000,000 ریال"
        rial, note = e.receipt_ocr.resolve_receipt_amount(ocr, None)
        self.assertIsNone(rial)
        self.assertIn("متفاوت", note)

    def test_photo_context_window(self):
        rows = [
            {"id": 1, "ts": 1000, "text": SILENTPING_ASK, "photo": False},
            {"id": 2, "ts": 1010, "text": "", "photo": True, "msg": "photo"},
            {"id": 3, "ts": 1020, "text": SILENTPING_CONFIRM, "photo": False},
        ]
        picked = e.pick_receipt_photo(rows, 1020)
        self.assertEqual(picked["id"], 2)
        context = e.context_text_for(rows, 1020, notice_id=3)
        self.assertIn("270,000", context)
        self.assertIsNone(e.pick_receipt_photo([{"id": 2, "ts": 10, "photo": True}], 200))


class ScanAndButtons(unittest.TestCase):
    def test_stale_and_already_confirmed_are_skipped(self):
        now = 1_700_000_000
        old = now - 31 * 60
        recent = now - 60
        phrase = ["آیا سند واریزی فوق مورد تایید است:"]
        self.assertEqual(
            e.scan_skip_reason(SILENTPING_CONFIRM, phrase, ["بله"], "بله", old, now=now),
            "stale",
        )
        self.assertEqual(
            e.scan_skip_reason(ETESALAT_NOTICE, None, ["✅ تایید شده"], "تایید پرداخت", recent, now=now),
            "confirmed",
        )
        self.assertIsNone(
            e.scan_skip_reason(SILENTPING_CONFIRM, phrase, ["بله"], "بله", recent, now=now)
        )
        self.assertEqual(
            e.scan_skip_reason("سلام", phrase, ["بله"], "بله", recent, now=now),
            "not_payment",
        )

    def test_done_button_is_not_approve(self):
        self.assertTrue(e.button_is_approve("بله", "بله"))
        self.assertTrue(e.button_is_approve("✅ بله", "بله"))
        self.assertFalse(e.button_is_approve("تایید شده", "تایید"))
        self.assertFalse(e.button_is_approve("✅ تایید شده", "تایید پرداخت"))
        self.assertFalse(e.approve_button_pending(["تایید شده"], "تایید"))
        self.assertTrue(e.approve_button_pending(["بله"], "بله"))
        self.assertTrue(e.approve_button_pending(None, "بله"))

    def test_same_shop_for_username_and_id(self):
        shop = {"id": "s", "tg": "silentping_bot", "tg_id": "7776469094"}
        index = {"silentping_bot": shop}
        shops = [shop]
        self.assertIs(e.shop_for_telegram(index, shops, "silentping_bot", "7776469094"), shop)
        self.assertIs(e.shop_for_telegram(index, shops, "", "7776469094"), shop)
        self.assertIsNone(e.shop_for_telegram(index, shops, "silentping_vpn", ""))

    def test_stats_key_is_username(self):
        shop = {"tg": "etesalat4bot", "bale": "etesalat4bot", "label": "«اتصالات» (@etesalat4bot)", "name": "اتصالات"}
        self.assertEqual(e.shop_stats_key(shop), "etesalat4bot")


class TelegramReconnect(unittest.TestCase):
    def test_empty_timeout_is_named(self):
        self.assertEqual(e.exc_text(TimeoutError()), "TimeoutError")

    def test_abandon_does_not_wait_on_a_hung_disconnect(self):
        class Slow:
            def is_connected(self):
                return True

            async def disconnect(self):
                await asyncio.sleep(30)

        async def never():
            await asyncio.sleep(30)

        async def run():
            waiter = asyncio.create_task(never())
            started = time.time()
            ok = await e.abandon_telegram(Slow(), waiter, timeout=0.3)
            return ok, time.time() - started, waiter.cancelled()

        import asyncio
        ok, elapsed, cancelled = asyncio.run(run())
        self.assertFalse(ok)
        self.assertLess(elapsed, 2.0)
        self.assertTrue(cancelled)


class ImmediateWakeAndOtpFilter(unittest.TestCase):
    def tearDown(self):
        e._used_sms_ids.clear()
        e._gw_loop = None
        e._wake_event = None
        e._stop_requested = False

    def test_fresh_deposits_never_forwards_otp_or_password(self):
        e._used_sms_ids.clear()
        now = int(time.time() * 1000) - 1000
        act = FakeActivity([
            {"id": "otp1", "sender": "BankMellat", "body": "رمز پویا: 552211 برای خرید 9,000,000", "date": now},
            {"id": "otp2", "sender": "BankMellat", "body": "Your OTP is 552188", "date": now},
            {"id": "ok", "sender": "BankMellat", "body": "واریز +2,000,000 به کارت 6104****1111", "date": now},
        ])
        rule = e.build_rule("واریز +1,000")
        rows = e.fresh_deposits(act, "mellat", rule)
        self.assertEqual([(r["sms_id"], r["rial"]) for r in rows], [("ok", 2_000_000)])
        self.assertFalse(e.check_bank_sms(act, 9000000, "mellat", rule)[0])

    def test_notify_inbox_changed_wakes_wait_for_work(self):
        import asyncio

        async def run():
            e._stop_requested = False
            loop = asyncio.get_running_loop()
            e._gw_loop = loop
            e._wake_event = asyncio.Event()
            loop.call_later(0.05, e.notify_inbox_changed)
            started = time.time()
            woke = await e.wait_for_work(5)
            return woke, time.time() - started

        woke, elapsed = asyncio.run(run())
        self.assertTrue(woke)
        self.assertLess(elapsed, 1.5)

    def test_wait_for_work_times_out_without_notify(self):
        import asyncio

        async def run():
            e._stop_requested = False
            e._gw_loop = asyncio.get_running_loop()
            e._wake_event = asyncio.Event()
            started = time.time()
            woke = await e.wait_for_work(0.2)
            return woke, time.time() - started

        woke, elapsed = asyncio.run(run())
        self.assertFalse(woke)
        self.assertGreaterEqual(elapsed, 0.15)

    def test_notify_returns_false_when_loop_not_running(self):
        e._gw_loop = None
        e._wake_event = None
        self.assertFalse(e.notify_inbox_changed())
        self.assertFalse(e.notify_network_restored())


if __name__ == "__main__":
    unittest.main()
