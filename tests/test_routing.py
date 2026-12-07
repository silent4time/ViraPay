"""Shared-card routing added with 2.2.0 (beta8 behaviour) plus Jalali display dates."""
import os
import sys
import types
import unittest

for name in ("telethon", "telethon.errors"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["telethon"].TelegramClient = object
sys.modules["telethon"].events = object
sys.modules["telethon.errors"].SessionPasswordNeededError = Exception
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))

import deposit_route as dr  # noqa: E402
import jalali  # noqa: E402
import virapay_engine as e  # noqa: E402


def card(cid, number, sender="Bank", account="", bank=""):
    return {
        "id": cid,
        "number": number,
        "sender": sender,
        "account_number": account,
        "bank_override": bank,
        "key": "id:" + cid,
    }


class PrintedGroups(unittest.TestCase):
    def test_prefix_and_last4(self):
        groups = e.extract_printed_groups("از 6037990011112001 به 4047****1234")
        self.assertEqual(groups[0], {"last4": "2001", "prefix": "6037"})
        self.assertEqual(groups[1]["last4"], "1234")
        self.assertEqual(groups[1]["prefix"], "4047")
        self.assertEqual(e.extract_card_last4s("از 6037990011112001 به 4047****1234"), ["2001", "1234"])

    def test_account_digits_prefer_full_number(self):
        self.assertEqual(e._account_digits({"account_number": "12-3456.7890", "account_last4": "0000"}), "1234567890")
        self.assertEqual(e.card_identifiers({"number": "6037990000001111", "account_number": "9999888877772001"}), ["1111", "2001"])


class SharedDecision(unittest.TestCase):
    def test_one_owner_is_sent(self):
        self.assertEqual(e.shared_decision(["a"], [], []), ("single", "a"))

    def test_site_owner_stays_in_review(self):
        # A shop that is not a local click-bot (a site, or a server-confirmed bot) is not in local_click_ids.
        self.assertEqual(e.shared_decision(["bot", "site"], ["bot"], ["bot"]), ("review", None))

    def test_exactly_one_open_order_is_sent(self):
        self.assertEqual(e.shared_decision(["a", "b"], ["a", "b"], ["b"]), ("single", "b"))

    def test_zero_or_two_open_orders_stay_in_review(self):
        self.assertEqual(e.shared_decision(["a", "b"], ["a", "b"], []), ("review", None))
        self.assertEqual(e.shared_decision(["a", "b"], ["a", "b"], ["a", "b"]), ("review", None))


class RouteSms(unittest.TestCase):
    def test_printed_digits_go_only_to_that_cards_shops(self):
        a = card("a", "6037990000001111")
        b = card("b", "6037990000002222")
        links = {"id:a": ["shop1", "shop2"], "id:b": ["shop2"]}
        pick, owners = e.route_sms([{"last4": "1111", "prefix": "6037"}], [a, b], links)
        self.assertEqual(pick["card"]["id"], "a")
        self.assertEqual(owners, ["shop1", "shop2"])

    def test_unknown_card_lists_every_shop_of_the_sender(self):
        a = card("a", "6037990000001111", sender="Resalat")
        b = card("b", "6219860000002222", sender="Resalat")
        links = {"id:a": ["s1"], "id:b": ["s2"]}
        pick, owners = e.route_sms([], [a, b], links)
        self.assertIsNone(pick["card"])
        self.assertEqual(owners, ["s1", "s2"])


class Banks(unittest.TestCase):
    def test_ansar_is_sepah_and_override_wins(self):
        self.assertEqual(dr.bank_code("انصار", ""), "SEP")
        self.assertEqual(dr.bank_code("", "6273810000000000"), "SEP")
        self.assertEqual(dr.bank_code("ملت", "6037990000000000", "رسالت"), "RES")
        self.assertEqual(dr.bank_code("unknown", "6063730000000000"), "MEH")


class AmountAndSender(unittest.TestCase):
    def test_amount_after_persian_or_ascii_comma(self):
        self.assertEqual(e.extract_deposit_rial("نصراله عزیز،10,500,000 ریال", {"plus": False, "word": None}), 10500000)
        self.assertEqual(e.extract_deposit_rial("عزیز,10,500,000 ریال", {"plus": False, "word": None}), 10500000)
        self.assertEqual(e.extract_deposit_rial("واریز 10,500,000 ریال", {"plus": False, "word": None}), 10500000)

    def test_variz_keeps_transfer_and_purchase_words(self):
        rule = {"plus": False, "word": None}
        self.assertEqual(e.extract_deposit_rial("واریز به کارت انتقال از خرید 2,000,000 ریال", rule), 2000000)
        self.assertIsNone(e.extract_deposit_rial("برداشت 2,000,000 ریال", rule))

    def test_phone_senders_match_on_last_ten_digits(self):
        self.assertTrue(e.sender_matches("09336576290", "+989336576290"))
        self.assertTrue(e.sender_matches("+989336576290", "09336576290"))
        self.assertFalse(e.sender_matches("09336576290", "09120000000"))
        self.assertTrue(e.sender_matches("۰۹۳۳۶۵۷۶۲۹۰", "+989336576290"))
        self.assertTrue(e.sender_matches("Resalat", "Bank Resalat"))
        self.assertFalse(e.sender_matches("Mellat", "Resalat"))

    def test_clock_skew_is_separate_from_a_rejected_token(self):
        self.assertEqual(e.vitrin_outcome(401, None, None, 1)[2], "توکن رد شد")
        self.assertEqual(e.vitrin_outcome(401, None, "clock_skew", 1)[2], "اختلاف ساعت")
        self.assertFalse(e.clock_is_skewed("Tue, 15 Nov 1994 08:12:31 GMT", now=784887151))
        self.assertTrue(e.clock_is_skewed("Tue, 15 Nov 1994 08:12:31 GMT", now=784887151 + 301))


class Inquiry(unittest.TestCase):
    def test_url_and_payload_match_the_payment_webhook(self):
        self.assertEqual(
            e.inquiry_url("https://shop.example.com/wp-json/viracard/v1/hook"),
            "https://shop.example.com/wp-json/viracard/v1/inquiry",
        )
        pay = e.vitrin_payment_payload("فروشگاه", 1500000, "sms1", "3000", "5670", 1765100000, "TRK", "5670", "1111", "2222")
        asked = e.inquiry_payload("فروشگاه", 1500000, "sms1", "3000", "5670", 1765100000, "TRK", "5670", "1111", "2222")
        self.assertEqual(asked["event"], "inquiry")
        self.assertEqual(set(asked) - {"event"}, set(pay) - {"event"})
        self.assertNotIn("sms_account", asked)

    def test_classify(self):
        self.assertEqual(e.classify_inquiry(200, {"ok": True, "v": 1, "match": "yes", "reason": "fit"}, None), "yes")
        self.assertEqual(e.classify_inquiry(200, {"ok": True, "v": 1, "match": "yes", "reason": "duplicate"}, None), "yes")
        self.assertEqual(e.classify_inquiry(200, {"ok": True, "v": 1, "match": "no", "reason": "none"}, None), "no")
        self.assertEqual(e.classify_inquiry(200, {"ok": True, "v": 1, "match": "ambiguous", "reason": "multiple"}, None), "unknown")
        self.assertEqual(e.classify_inquiry(404, {"code": "rest_no_route"}, None), "unknown")
        self.assertEqual(e.classify_inquiry(401, {"ok": False, "error": "unauthorized"}, None), "error")
        self.assertEqual(e.classify_inquiry(429, {"ok": False, "error": "limited"}, None), "error")
        self.assertEqual(e.classify_inquiry(None, None, "timed out"), "error")

    def test_one_yes_sends_when_no_bot_matches(self):
        self.assertEqual(
            e.resolve_shared_inquiry(["site-a", "site-b"], ["site-a", "site-b"], {"site-a": "yes", "site-b": "no"}, [], []),
            ("send", "site-a"),
        )

    def test_unknown_or_two_yes_or_a_bot_stays_in_review(self):
        owners = ["site-a", "site-b", "bot"]
        vitrins = ["site-a", "site-b"]
        self.assertEqual(
            e.resolve_shared_inquiry(owners, vitrins, {"site-a": "yes", "site-b": "unknown"}, ["bot"], []),
            ("review", None),
        )
        self.assertEqual(
            e.resolve_shared_inquiry(owners, vitrins, {"site-a": "yes", "site-b": "error"}, ["bot"], []),
            ("retry", None),
        )
        self.assertEqual(
            e.resolve_shared_inquiry(owners, vitrins, {"site-a": "yes", "site-b": "yes"}, ["bot"], []),
            ("review", None),
        )
        self.assertEqual(
            e.resolve_shared_inquiry(owners, vitrins, {"site-a": "yes", "site-b": "no"}, ["bot"], ["bot"]),
            ("review", None),
        )
        self.assertEqual(
            e.resolve_shared_inquiry(["site", "pipe"], ["site"], {"site": "yes"}, [], []),
            ("review", None),
        )

    def test_no_vitrin_keeps_the_click_bot_rule(self):
        self.assertEqual(
            e.resolve_shared_inquiry(["a", "b"], [], {}, ["a", "b"], ["b"]),
            ("single", "b"),
        )


class JalaliDates(unittest.TestCase):
    def test_nowruz_2026(self):
        self.assertEqual(jalali.format_date(2026, 3, 21, persian=False), "1405/01/01")
        self.assertTrue(jalali.format_date(2026, 3, 21).startswith("۱۴۰۵"))
