"""Beta4: real transaction statuses (one row per SMS) and multi-card digit matching.

No network, no Android: the signed POST is patched. Run:  python3 -m unittest discover -s tests -v
"""
import json, os, sys, tempfile, threading, time, types, unittest

for name in ("telethon", "telethon.errors"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["telethon"].TelegramClient = object
sys.modules["telethon"].events = object
sys.modules["telethon.errors"].SessionPasswordNeededError = Exception
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import virapay_engine as e  # noqa: E402
import deposit_route as dr  # noqa: E402
import vp1  # noqa: E402

PLUS = {"plus": True, "word": None}
WORD = {"plus": False, "word": "واریز"}
EMPTY = {"plus": False, "word": None}
SECRET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"

MEHR_FORMS = ("4047…2001", "4047..2001", "4047xx2001", "4047xxxxxxxxxx2001", "4047****2001", "4047 **** 2001")


class DigitForms(unittest.TestCase):
    def test_every_printed_form_gives_the_last_four(self):
        for form in MEHR_FORMS:
            with self.subTest(form):
                self.assertEqual(e.extract_card_last4s("حساب %s\n500,000+" % form), ["2001"])

    def test_persian_digits_and_sms_order(self):
        self.assertEqual(e.extract_card_last4s("از ۶۰۳۷…۱۲۳۴ به ۴۰۴۷xx۲۰۰۱"), ["1234", "2001"])
        self.assertEqual(e.extract_card_last4s("به 4047..2001 از 6037****1234"), ["2001", "1234"])

    def test_digit_chunks_are_never_the_amount(self):
        for form in MEHR_FORMS:
            sample = "%s\n500,000+\n1405/9/14-16:03\nمانده:924,473" % form
            for rule in (PLUS, WORD, EMPTY):
                with self.subTest((form, str(rule))):
                    self.assertEqual(e.extract_deposit_rial(sample, rule), 500_000)
                    self.assertEqual(dr.deposit_rial(sample, rule, e.extract_deposit_rial), 500_000)
        # the amount comes after the account on a deposit-word SMS too
        for form in MEHR_FORMS:
            with self.subTest(form):
                self.assertEqual(e.extract_deposit_rial("واریز به %s مبلغ 2,500,000 ریال" % form, WORD), 2_500_000)
                self.assertEqual(e.extract_deposit_rial("واریز %s 2,500,000" % form, WORD), 2_500_000)

    def test_withdrawal_with_account_form_is_not_a_deposit(self):
        sample = "4047…2001\n500,000-\n1405/9/14-16:03\nمانده:924,473"
        self.assertIsNone(dr.deposit_rial(sample, PLUS, e.extract_deposit_rial))

    def test_plain_numbers_and_amounts_are_not_digit_groups(self):
        self.assertEqual(e.extract_card_last4s("واریز 2,500,000 ریال مانده 12,345,678 تاریخ 1405/09/14"), [])


def card(number="", account="", sender="mehr"):
    return {"number": number, "account_last4": account, "sender": sender, "rule": PLUS}


class Attribution(unittest.TestCase):
    A = card("6037990000001111")
    B = card("6037990000003333", account="2001")

    def test_card_number_digits_pick_the_card(self):
        r = e.attribute_sms_card(["1111"], [self.A, self.B])
        self.assertIs(r["card"], self.A)
        self.assertEqual((r["match"], r["card_last4"], r["sms_card_last4"], r["sms_account_last4"], r["dest_last4"]),
                         ("digits", "1111", "1111", "1111", "1111"))

    def test_account_digits_pick_the_card(self):
        r = e.attribute_sms_card(["2001"], [self.A, self.B])
        self.assertIs(r["card"], self.B)
        self.assertEqual((r["card_last4"], r["sms_card_last4"], r["sms_account_last4"], r["dest_last4"]),
                         ("3333", "", "2001", "2001"))

    def test_payer_digits_are_kept_apart(self):
        r = e.attribute_sms_card(["9999", "2001"], [self.A, self.B])
        self.assertEqual((r["dest_last4"], r["payer_last4"]), ("2001", "9999"))

    def test_same_sender_without_digit_match_is_not_guessed(self):
        r = e.attribute_sms_card([], [self.A, self.B])
        self.assertIsNone(r["card"])
        self.assertEqual((r["match"], r["card_last4"], r["sms_account_last4"], r["dest_last4"], r["payer_last4"]),
                         ("none", "", "", "", ""))
        r = e.attribute_sms_card(["9999", "8888"], [self.A, self.B])
        self.assertEqual((r["card"], r["card_last4"], r["sms_account_last4"], r["dest_last4"]), (None, "", "", ""))

    def test_one_printed_group_without_match_is_sent_as_printed(self):
        r = e.attribute_sms_card(["7777"], [self.A, self.B])
        self.assertIsNone(r["card"])
        self.assertEqual((r["card_last4"], r["sms_account_last4"], r["dest_last4"]), ("", "7777", "7777"))

    def test_two_cards_printed_is_ambiguous(self):
        r = e.attribute_sms_card(["1111", "2001"], [self.A, self.B])
        self.assertEqual((r["match"], r["card"], r["card_last4"], r["sms_account_last4"], r["dest_last4"]),
                         ("ambiguous", None, "", "", ""))

    def test_single_card_of_the_sender_is_unambiguous_even_without_digits(self):
        r = e.attribute_sms_card([], [self.A])
        self.assertEqual((r["match"], r["card_last4"], r["sms_account_last4"], r["dest_last4"]), ("sender", "1111", "", "1111"))

    def test_single_card_with_account_form_printed(self):
        r = e.attribute_sms_card(["2001"], [card("6037990000001111")])
        self.assertEqual((r["card_last4"], r["sms_account_last4"], r["sms_card_last4"], r["dest_last4"], r["payer_last4"]),
                         ("1111", "2001", "", "2001", ""))

    def test_stub_card_without_number(self):
        r = e.attribute_sms_card(["2001"], [card("")])
        self.assertEqual((r["card_last4"], r["sms_account_last4"]), ("", "2001"))


class Payload(unittest.TestCase):
    def test_exact_fields(self):
        p = e.vitrin_payment_payload("shop", 500000, "77", "mehr", "3333", 1700000000, "T1", "", "9999", "2001")
        self.assertEqual(list(p), ["event", "source", "store", "rial", "toman", "sms_id", "sender", "card_last4",
                                   "occurred_at", "tracking", "sms_account_last4", "payer_last4"])
        self.assertEqual((p["card_last4"], p["sms_account_last4"], p["payer_last4"]), ("3333", "2001", "9999"))
        self.assertNotIn("sms_card_last4", p)

    def test_ambiguous_has_empty_card_last4_and_no_account_key(self):
        p = e.vitrin_payment_payload("shop", 500000, "77", "mehr")
        self.assertEqual(p["card_last4"], "")
        self.assertNotIn("sms_account_last4", p)

    def test_legacy_call_is_unchanged(self):
        p = e.vitrin_payment_payload("s", 1000, "1", "b", "7890", 1700000000, "", "7890", "1111")
        self.assertEqual((p["sms_card_last4"], p["payer_last4"]), ("7890", "1111"))


class Outcomes(unittest.TestCase):
    def test_site_replies(self):
        cases = [
            ((200, {"ok": True, "result": "paid", "order_id": 5}, None), ("done", e.ST_CONFIRMED)),
            ((200, {"ok": True, "result": "waiting"}, None), ("done", e.ST_NO_MATCH)),
            ((200, {"ok": True, "result": "review", "order_id": 5}, None), ("done", e.ST_REVIEW)),
            ((200, {"ok": True, "result": "ambiguous"}, None), ("done", e.ST_REVIEW)),
            ((200, {"ok": True, "result": "duplicate"}, None), ("done", e.ST_SENT)),
            ((200, {"ok": True, "result": "busy"}, None), ("retry", e.ST_FAILED)),
            ((200, None, None), ("done", e.ST_SENT)),
            ((200, {"ok": True}, None), ("done", e.ST_SENT)),
            ((401, {"error": "unauthorized"}, None), ("auth", e.ST_FAILED)),
            ((429, None, None), ("retry", e.ST_FAILED)),
            ((503, None, None), ("retry", e.ST_FAILED)),
            ((None, None, "timeout"), ("retry", e.ST_FAILED)),
        ]
        for args, want in cases:
            with self.subTest(args):
                action, st, detail = e.vitrin_outcome(*args, 1)
                self.assertEqual((action, st), want)
                self.assertTrue(detail)

    def test_400_is_retried_then_dropped(self):
        self.assertEqual(e.vitrin_outcome(400, {"error": "payment"}, None, 1)[0], "retry")
        self.assertEqual(e.vitrin_outcome(400, {"error": "payment"}, None, 3)[0], "poison")

    def test_order_number_in_detail(self):
        self.assertIn("5", e.vitrin_outcome(200, {"result": "paid", "order_id": 5}, None, 1)[2])


class FakeActivity:
    def __init__(self, inbox):
        self.inbox = inbox
        self.logs, self.rows, self.sms = [], [], []

    def getSmsInboxJson(self): return json.dumps(self.inbox)
    def appendLog(self, m): self.logs.append(m)
    def setConnection(self, s): pass
    def setChannelConnection(self, c, s): pass
    def recordTransaction(self, *a, **k): self.rows.append(("legacy",) + a)
    def recordTransactionStatus(self, bot, card, rial, sms_id, status, source="", bank="", user="", detail=""):
        self.rows.append((bot, card, rial, sms_id, status, source, bank, user, detail))
    def sendVp1Sms(self, line, text):
        self.sms.append((line, text))
        return "ok"


def run_loop(act, cfg, seconds=2.0):
    work = tempfile.mkdtemp()
    t = threading.Thread(target=e.start_gateway_loop, args=(act, work, 0, "", json.dumps(cfg)), daemon=True)
    t.start()
    time.sleep(seconds)
    e.stop_gateway()
    t.join(5)
    return work


def now_sms(sid, body, sender="Mehr", ago=2000):
    return {"id": sid, "sender": sender, "body": body, "date": int(time.time() * 1000) - ago}


class VitrinLoop(unittest.TestCase):
    def setUp(self):
        e._used_sms_ids.clear()
        self.orig = (e.post_signed_json_body, e.VITRIN_SMS_SECONDS, e.SMS_MAX_AGE_MS, dr.MAX_AGE_SECONDS)
        e.VITRIN_SMS_SECONDS = 0.2
        self.posts = []
        self.replies = []

    def tearDown(self):
        e.post_signed_json_body, e.VITRIN_SMS_SECONDS, e.SMS_MAX_AGE_MS, dr.MAX_AGE_SECONDS = self.orig
        e._used_sms_ids.clear()

    def reply_with(self, *replies):
        self.replies = list(replies)

        def post(url, token, payload, **kw):
            if payload.get("event") == "ping":
                return 200, {"ok": True, "event": "ping"}, None
            self.posts.append(payload)
            return self.replies.pop(0) if len(self.replies) > 1 else self.replies[0]
        e.post_signed_json_body = post

    def cfg(self, cards, **extra):
        bot = {"id": "site", "kind": "vitrin", "name": "سایت من", "api_url": "https://shop.example.com/wp-json/viracard/v1/hook",
               "api_token": "secret-token-value", "cards": cards}
        bot.update(extra)
        return {"bots": [bot], "channels": {"telegram": {"enabled": False}, "bale": {"enabled": False}}}

    def mehr_cards(self):
        return [
            {"number": "6037990000001111", "sender": "Mehr", "sample": "4047xxxxxxxxxx2001\n500,000+\n1405/9/14-16:03\nمانده:924,473"},
            {"number": "6037990000003333", "account_last4": "2001", "sender": "Mehr",
             "sample": "4047xxxxxxxxxx2001\n500,000+\n1405/9/14-16:03\nمانده:924,473"},
        ]

    MEHR = "4047…2001\n500,000+\n1405/9/14-16:03\nمانده:924,473"

    def test_paid_is_confirmed_and_consumed_once(self):
        self.reply_with((200, {"ok": True, "event": "payment", "result": "paid", "order_id": 12}, None))
        act = FakeActivity([now_sms("41", self.MEHR)])
        run_loop(act, self.cfg(self.mehr_cards()))
        self.assertEqual(len(self.posts), 1)
        self.assertIn("41", e._used_sms_ids)
        rows = [r for r in act.rows]
        self.assertEqual([(r[3], r[4], r[2]) for r in rows], [("41", e.ST_CONFIRMED, 500000)])
        self.assertIn("12", rows[0][8])

    def test_no_matching_order_is_consumed_and_not_resent(self):
        self.reply_with((200, {"ok": True, "event": "payment", "result": "waiting", "order_id": 0}, None))
        act = FakeActivity([now_sms("42", self.MEHR)])
        run_loop(act, self.cfg(self.mehr_cards()), seconds=2.0)
        self.assertEqual(len(self.posts), 1, act.logs)
        self.assertIn("42", e._used_sms_ids)
        self.assertEqual([r[4] for r in act.rows], [e.ST_NO_MATCH])
        self.assertFalse([r for r in act.rows if r[4] == e.ST_CONFIRMED])

    def test_review_is_not_confirmed(self):
        self.reply_with((200, {"ok": True, "event": "payment", "result": "ambiguous", "order_id": 0}, None))
        act = FakeActivity([now_sms("43", self.MEHR)])
        run_loop(act, self.cfg(self.mehr_cards()))
        self.assertEqual([r[4] for r in act.rows], [e.ST_REVIEW])

    def test_failure_then_success_updates_the_same_sms_id(self):
        self.reply_with((503, None, None), (None, None, "timeout"),
                        (200, {"ok": True, "event": "payment", "result": "paid", "order_id": 9}, None))
        act = FakeActivity([now_sms("44", self.MEHR)])
        run_loop(act, self.cfg(self.mehr_cards()), seconds=2.5)
        self.assertEqual([r[3] for r in act.rows], ["44"] * len(act.rows))
        self.assertEqual([r[4] for r in act.rows][0], e.ST_FAILED)
        self.assertEqual([r[4] for r in act.rows][-1], e.ST_CONFIRMED)
        self.assertEqual(len(self.posts), 3)
        self.assertIn("44", e._used_sms_ids)

    def test_busy_is_retried_not_consumed(self):
        self.reply_with((200, {"ok": True, "result": "busy"}, None))
        act = FakeActivity([now_sms("45", self.MEHR)])
        run_loop(act, self.cfg(self.mehr_cards()), seconds=1.2)
        self.assertGreaterEqual(len(self.posts), 2)
        self.assertNotIn("45", e._used_sms_ids)
        self.assertEqual({r[4] for r in act.rows}, {e.ST_FAILED})

    def test_expired_when_never_delivered_in_time(self):
        dr.MAX_AGE_SECONDS = 1
        e.SMS_MAX_AGE_MS = 1500
        self.reply_with((503, None, None))
        act = FakeActivity([now_sms("46", self.MEHR, ago=200)])
        run_loop(act, self.cfg(self.mehr_cards()), seconds=3.5)
        self.assertEqual([r[4] for r in act.rows][0], e.ST_FAILED)
        self.assertEqual([r[4] for r in act.rows][-1], e.ST_EXPIRED)
        self.assertEqual({r[3] for r in act.rows}, {"46"})
        self.assertTrue([m for m in act.logs if "ارسال نمی‌شود" in m])

    def test_dotted_account_and_prefix_pick_the_right_card(self):
        self.reply_with((200, {"ok": True, "result": "paid", "order_id": 1}, None))
        act = FakeActivity([now_sms("71", self.MEHR)])
        cards = [
            {"number": "6037990000001111", "account_number": "5058.999.0002001", "sender": "Mehr",
             "sample": "+1,000"},
            {"number": "6037990000003333", "account_number": "4047.123.0002001", "sender": "Mehr",
             "sample": "+1,000"},
        ]
        run_loop(act, self.cfg(cards))
        self.assertEqual(len(self.posts), 1)
        p = self.posts[0]
        self.assertEqual((p["card_last4"], p["sms_account_last4"], p["rial"]), ("3333", "2001", 500000))
        self.assertNotIn("40471230002001", str(p))
        self.assertNotIn("account_number", p)
        self.assertEqual(act.rows[0][1], "6037990000003333")

    def test_legacy_account_last4_still_picks_the_card_in_the_loop(self):
        self.reply_with((200, {"ok": True, "result": "paid", "order_id": 1}, None))
        act = FakeActivity([now_sms("72", self.MEHR)])
        cards = [
            {"number": "6037990000001111", "sender": "Mehr", "sample": "+1,000"},
            {"number": "6037990000003333", "account_last4": "2001", "sender": "Mehr", "sample": "+1,000"},
        ]
        run_loop(act, self.cfg(cards))
        self.assertEqual((self.posts[0]["card_last4"], self.posts[0]["sms_account_last4"]), ("3333", "2001"))
        self.assertEqual(act.rows[0][1], "6037990000003333")

    def test_account_digits_pick_the_right_card_in_the_payload(self):
        self.reply_with((200, {"ok": True, "result": "paid", "order_id": 1}, None))
        act = FakeActivity([now_sms("47", self.MEHR)])
        run_loop(act, self.cfg(self.mehr_cards()))
        self.assertEqual(len(self.posts), 1)
        p = self.posts[0]
        self.assertEqual((p["card_last4"], p["sms_account_last4"], p["rial"], p["sender"]), ("3333", "2001", 500000, "Mehr"))
        self.assertNotIn("sms_card_last4", p)
        self.assertEqual(act.rows[0][1], "6037990000003333")  # the stats row belongs to that card

    def test_same_sender_cards_without_digit_match_send_once_without_card(self):
        self.reply_with((200, {"ok": True, "result": "waiting"}, None))
        act = FakeActivity([now_sms("48", "واریز +500,000 ریال\nمانده:924,473")])
        cards = self.mehr_cards()
        for c in cards:
            c["sample"] = "واریز +500,000 ریال\nمانده:924,473"
        run_loop(act, self.cfg(cards))
        self.assertEqual(len(self.posts), 1)
        self.assertEqual(self.posts[0]["card_last4"], "")
        self.assertNotIn("sms_account_last4", self.posts[0])
        self.assertIn("48", e._used_sms_ids)

    def test_single_card_posts_card_and_printed_account(self):
        self.reply_with((200, {"ok": True, "result": "paid", "order_id": 3}, None))
        act = FakeActivity([now_sms("49", self.MEHR)])
        run_loop(act, self.cfg(self.mehr_cards()[:1]))
        p = self.posts[0]
        self.assertEqual((p["card_last4"], p["sms_account_last4"]), ("1111", "2001"))

    def test_otp_is_never_sent(self):
        self.reply_with((200, {"ok": True, "result": "paid"}, None))
        act = FakeActivity([now_sms("50", "رمز پویا: 552211 برای خرید 9,000,000 4047…2001")])
        run_loop(act, self.cfg(self.mehr_cards()), seconds=1.0)
        self.assertEqual(self.posts, [])
        self.assertEqual(act.rows, [])




class FullAccount(unittest.TestCase):
    def test_printed_groups_include_prefix(self):
        for form in MEHR_FORMS:
            with self.subTest(form):
                groups = e.extract_printed_groups("حساب %s\n500,000+" % form)
                self.assertEqual(len(groups), 1)
                self.assertEqual(groups[0]["last4"], "2001")
                self.assertEqual(groups[0]["prefix"], "4047")
        self.assertEqual(e.extract_card_last4s("4047…2001"), ["2001"])

    def test_dotted_account_number_matches_last_four(self):
        c = {"number": "6063731313090012", "account_number": "4047.123.0002001", "sender": "mehr"}
        self.assertEqual(e.card_identifiers(c), ["0012", "2001"])
        r = e.attribute_sms_card(["2001"], [c])
        self.assertIs(r["card"], c)
        self.assertEqual((r["card_last4"], r["sms_account_last4"], r["dest_last4"]), ("0012", "2001", "2001"))

    def test_persian_and_separator_forms_normalize(self):
        dotted = {"number": "6063731313090012", "account_number": "۴۰۴۷.۱۲۳.۰۰۰۲۰۰۱", "sender": "mehr"}
        dashed = {"number": "6063731313090012", "account_number": "4047-123-0002001", "sender": "mehr"}
        self.assertEqual(e._account_digits(dotted), "40471230002001")
        self.assertEqual(e._account_digits(dashed), "40471230002001")
        self.assertEqual(e.attribute_sms_card(["2001"], [dotted])["card"], dotted)

    def test_legacy_account_last4_still_matches(self):
        legacy = {"number": "6063731313090012", "account_last4": "2001", "sender": "mehr"}
        r = e.attribute_sms_card(["2001"], [legacy])
        self.assertIs(r["card"], legacy)
        # prefix in the SMS is not required of a last-4-only stored account
        r = e.attribute_sms_card([{"last4": "2001", "prefix": "4047"}], [legacy])
        self.assertIs(r["card"], legacy)
        self.assertEqual(r["sms_account_last4"], "2001")

    def test_prefix_disambiguates_same_last_four(self):
        a = {"number": "6063731313090012", "account_number": "4047.123.0002001", "sender": "mehr"}
        b = {"number": "6063730000003333", "account_number": "5058.999.0002001", "sender": "mehr"}
        r = e.attribute_sms_card([{"last4": "2001", "prefix": "4047"}], [a, b])
        self.assertIs(r["card"], a)
        self.assertEqual((r["match"], r["sms_account_last4"], r["card_last4"]), ("digits", "2001", "0012"))
        r = e.attribute_sms_card([{"last4": "2001", "prefix": "5058"}], [a, b])
        self.assertIs(r["card"], b)
        # last-4 only, no prefix: still ambiguous
        r = e.attribute_sms_card(["2001"], [a, b])
        self.assertEqual(r["match"], "ambiguous")
        self.assertIsNone(r["card"])

    def test_payload_does_not_include_full_account(self):
        p = e.vitrin_payment_payload("shop", 500000, "77", "mehr", "0012", 1700000000, "T1", "", "9999", "2001")
        self.assertEqual((p["card_last4"], p["sms_account_last4"], p["payer_last4"]), ("0012", "2001", "9999"))
        joined = " ".join(str(v) for v in p.values())
        self.assertNotIn("4047", joined)
        self.assertNotIn("account_number", p)
        self.assertNotIn("sms_account_number", p)

    def test_loop_uses_full_account_and_keeps_wire_last4(self):
        # local copy of Outcomes helpers would be heavy; attribute + identifiers cover matching.
        # A dotted account still yields sms_account_last4 = printed last-4, never the full number.
        a = {"number": "6037990000003333", "account_number": "4047.123.0002001", "sender": "Mehr"}
        groups = e.extract_printed_groups("4047…2001\n500,000+\n1405/9/14-16:03")
        r = e.attribute_sms_card(groups, [a])
        self.assertEqual(r["sms_account_last4"], "2001")
        self.assertEqual(r["card_last4"], "3333")
        self.assertNotIn("40471230002001", r.values())


class PipelineStatuses(unittest.TestCase):
    def setUp(self):
        e._used_sms_ids.clear()
        self.orig = (e.post_signed_json_body, e.VITRIN_SMS_SECONDS)
        e.VITRIN_SMS_SECONDS = 0.2
        self.posts = []

    def tearDown(self):
        e.post_signed_json_body, e.VITRIN_SMS_SECONDS = self.orig
        e._used_sms_ids.clear()

    def site_cfg(self, deliver, cards, account=""):
        return {"bots": [{
            "id": "site", "kind": "vitrin", "name": "سایت", "api_url": "https://shop.example.com/wp-json/viracard/v1/hook",
            "api_token": "secret-token-value", "cards": cards,
            "dest": {"kind": "wc", "store": "W7K2", "secret": SECRET, "mac_len": 8, "line_primary": "50001234",
                     "deliver": deliver, "vp1_enabled": True, "vp1_always": True},
        }], "channels": {"telegram": {"enabled": False}, "bale": {"enabled": False}}}

    def test_vitrin_pipeline_reports_the_site_result(self):
        for result, want in (("paid", e.ST_CONFIRMED), ("waiting", e.ST_NO_MATCH), ("review", e.ST_REVIEW)):
            with self.subTest(result):
                e._used_sms_ids.clear()
                e.post_signed_json_body = lambda url, token, payload, _r=result, **kw: (
                    self.posts.append(payload) or (200, {"ok": True, "event": "payment", "result": _r, "order_id": 4}, None))
                act = FakeActivity([now_sms("61", "4047…2001\n500,000+\n1405/9/14-16:03\nمانده:924,473")])
                cards = [{"number": "6037990000001111", "account_last4": "2001", "sender": "Mehr", "sample": "+1,000"}]
                run_loop(act, self.site_cfg("both", cards), seconds=1.5)
                self.assertEqual(act.rows[-1][4], want, act.logs)
                self.assertEqual(act.rows[-1][0], "سایت")          # shop key, not the display label
                self.assertEqual(act.rows[-1][2], 500000)
                self.assertEqual(act.rows[-1][3], "61")

    def test_vp1_last4_is_the_printed_digits(self):
        e.post_signed_json_body = lambda url, token, payload, **kw: (503, None, None)
        for account, want in (("2001", "2001"), ("", "2001")):
            with self.subTest(account):
                e._used_sms_ids.clear()
                act = FakeActivity([now_sms("62", "4047…2001\n500,000+\n1405/9/14-16:03\nمانده:924,473")])
                cards = [{"number": "6037990000001111", "account_last4": account, "sender": "Mehr", "sample": "+1,000"}]
                run_loop(act, self.site_cfg("vp1", cards), seconds=1.5)
                self.assertEqual(len(act.sms), 1, act.logs)
                parsed = vp1.parse(act.sms[0][1])
                self.assertEqual((parsed["rial"], parsed["last4"]), (500000, want))

    def test_vp1_last4_empty_when_two_same_sender_cards_and_no_digits(self):
        e.post_signed_json_body = lambda url, token, payload, **kw: (503, None, None)
        act = FakeActivity([now_sms("63", "واریز +500,000 ریال\nمانده:924,473")])
        cards = [{"number": "6037990000001111", "sender": "Mehr", "sample": "واریز +1,000"},
                 {"number": "6037990000003333", "sender": "Mehr", "sample": "واریز +1,000"}]
        run_loop(act, self.site_cfg("vp1", cards), seconds=1.5)
        self.assertEqual(len(act.sms), 1)
        self.assertEqual(vp1.parse(act.sms[0][1])["last4"], "")

    def test_old_row_text_says_thirty_minutes(self):
        src = open(os.path.join(os.path.dirname(e.__file__), "virapay_engine.py"), encoding="utf-8").read()
        self.assertNotIn("بیش از یک روز", src)
        self.assertIn("بیش از ۳۰ دقیقه", src)


if __name__ == "__main__":
    unittest.main()
