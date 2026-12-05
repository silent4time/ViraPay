"""Beta8: independent cards linked to up to 10 shops; one card may serve several shops.

Safety rule tested here: an SMS whose card is linked to several shops is never sent to a site or a
server-confirmed bot automatically (ViraCard confirms on receipt and has no dry-run), and a click-mode
bot is clicked only when exactly one linked shop has an open order of that amount.
Run:  python3 -m unittest discover -s tests -v
"""
import os, sys, types, unittest

for name in ("telethon", "telethon.errors"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["telethon"].TelegramClient = object
sys.modules["telethon"].events = object
sys.modules["telethon.errors"].SessionPasswordNeededError = Exception
sys.path.insert(0, os.path.dirname(__file__))
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import virapay_engine as e  # noqa: E402
import deposit_route as dr  # noqa: E402
from test_beta4 import FakeActivity, run_loop, now_sms, PLUS  # noqa: E402

SAMPLE = "4047xxxxxxxxxx2001\n500,000+\n1405/9/14-16:03\nمانده:924,473"
A = {"id": "c1", "number": "6037990000001111", "sender": "Mehr", "sample": SAMPLE}
B = {"id": "c2", "number": "6037990000003333", "sender": "Mehr", "sample": SAMPLE}
SMS_A = "6037…1111\n500,000+\n1405/9/14-16:03\nمانده:924,473"
SMS_B = "6037…3333\n500,000+\n1405/9/14-16:03\nمانده:924,473"
SMS_NONE = "500,000+\n1405/9/14-16:03\nمانده:924,473"


def ecard(cid, number, sender="mehr"):
    c = {"id": cid, "number": number, "sender": sender, "rule": PLUS}
    c["key"] = e.card_key(c)
    return c


class PureRouting(unittest.TestCase):
    a = ecard("c1", "6037990000001111")
    b = ecard("c2", "6037990000003333")

    def test_card_key_prefers_id(self):
        self.assertEqual(e.card_key({"id": "c9", "number": "1"}), "id:c9")
        self.assertEqual(e.card_key({"number": "6037 9900 0000 1111", "sender": "Mehr"}),
                         e.card_key({"number": "6037990000001111", "sender": "mehr"}))

    def test_digits_route_to_the_card_owner_only(self):
        links = {self.a["key"]: ["s1"], self.b["key"]: ["s2"]}
        pick, owners = e.route_sms(["3333"], [self.a, self.b], links)
        self.assertIs(pick["card"], self.b)
        self.assertEqual(owners, ["s2"])

    def test_shared_card_has_every_linked_shop_as_owner(self):
        links = {self.a["key"]: ["s1", "s2", "s3"]}
        pick, owners = e.route_sms(["1111"], [self.a], links)
        self.assertIs(pick["card"], self.a)
        self.assertEqual(owners, ["s1", "s2", "s3"])

    def test_no_digits_with_two_cards_is_owned_by_both_shops(self):
        links = {self.a["key"]: ["s1"], self.b["key"]: ["s2"]}
        pick, owners = e.route_sms([], [self.a, self.b], links)
        self.assertIsNone(pick["card"])
        self.assertEqual(owners, ["s1", "s2"])

    def test_shared_decision(self):
        self.assertEqual(e.shared_decision(["s1"], [], []), ("single", "s1"))
        # a site among the owners: never automatic
        self.assertEqual(e.shared_decision(["s1", "site"], ["s1"], ["s1"]), ("review", None))
        # all click bots, exactly one open order of the amount
        self.assertEqual(e.shared_decision(["k1", "k2"], ["k1", "k2"], ["k2"]), ("single", "k2"))
        # all click bots, both waiting for the same amount: ambiguous
        self.assertEqual(e.shared_decision(["k1", "k2"], ["k1", "k2"], ["k1", "k2"]), ("review", None))
        self.assertEqual(e.shared_decision(["k1", "k2"], ["k1", "k2"], []), ("review", None))
        self.assertEqual(e.shared_decision([], [], []), ("review", None))


class SharedSites(unittest.TestCase):
    def setUp(self):
        e._used_sms_ids.clear()
        self.orig = (e.post_signed_json_body, e.VITRIN_SMS_SECONDS)
        e.VITRIN_SMS_SECONDS = 0.2
        self.posts = []

        def post(url, token, payload, **kw):
            if payload.get("event") == "ping":
                return 200, {"ok": True, "event": "ping"}, None
            self.posts.append((url, payload))
            return 200, {"ok": True, "event": "payment", "result": "paid", "order_id": 7}, None
        e.post_signed_json_body = post

    def tearDown(self):
        e.post_signed_json_body, e.VITRIN_SMS_SECONDS = self.orig
        e._used_sms_ids.clear()

    def site(self, sid, cards, **extra):
        bot = {"id": sid, "kind": "vitrin", "name": "سایت " + sid,
               "api_url": "https://%s.example.com/wp-json/viracard/v1/hook" % sid,
               "api_token": "token-" + sid, "cards": cards}
        bot.update(extra)
        return bot

    def cfg(self, *bots):
        return {"bots": list(bots), "channels": {"telegram": {"enabled": False}, "bale": {"enabled": False}}}

    def test_shared_card_two_sites_is_never_posted_and_reviewed_in_both(self):
        act = FakeActivity([now_sms("81", SMS_A)])
        run_loop(act, self.cfg(self.site("s1", [A]), self.site("s2", [A])))
        self.assertEqual(self.posts, [])
        self.assertIn("81", e._used_sms_ids)
        rows = sorted((r[0], r[3], r[4]) for r in act.rows)
        self.assertEqual([(r[1], r[2]) for r in rows], [("81", e.ST_REVIEW), ("81", e.ST_REVIEW)])
        self.assertEqual(len({r[0] for r in rows}), 2)
        detail = act.rows[0][8]
        self.assertIn("سایت s1", detail)
        self.assertIn("سایت s2", detail)

    def test_shared_card_is_not_resent_on_later_polls(self):
        act = FakeActivity([now_sms("82", SMS_A)])
        run_loop(act, self.cfg(self.site("s1", [A]), self.site("s2", [A])), seconds=1.5)
        self.assertEqual(len([r for r in act.rows if r[3] == "82"]), 2)

    def test_digits_send_the_sms_only_to_the_owner_site(self):
        act = FakeActivity([now_sms("83", SMS_B)])
        run_loop(act, self.cfg(self.site("s1", [A]), self.site("s2", [B])))
        self.assertEqual(len(self.posts), 1)
        self.assertIn("s2.example.com", self.posts[0][0])
        self.assertEqual([r[4] for r in act.rows], [e.ST_CONFIRMED])

    def test_old_bug_one_card_shop_no_longer_grabs_another_shops_sms(self):
        # beta7: s1 (single Mehr card) took any Mehr SMS, even one printed with s2's card digits
        act = FakeActivity([now_sms("84", SMS_B)])
        run_loop(act, self.cfg(self.site("s1", [A]), self.site("s2", [B])))
        self.assertFalse([p for p in self.posts if "s1.example.com" in p[0]])

    def test_no_digits_two_shops_same_bank_goes_to_review(self):
        act = FakeActivity([now_sms("85", SMS_NONE)])
        run_loop(act, self.cfg(self.site("s1", [A]), self.site("s2", [B])))
        self.assertEqual(self.posts, [])
        self.assertEqual(sorted(r[4] for r in act.rows), [e.ST_REVIEW, e.ST_REVIEW])

    def test_single_shop_single_card_is_unchanged(self):
        act = FakeActivity([now_sms("86", SMS_NONE)])
        run_loop(act, self.cfg(self.site("s1", [A])))
        self.assertEqual(len(self.posts), 1)
        self.assertEqual([r[4] for r in act.rows], [e.ST_CONFIRMED])

    def test_one_card_in_ten_shops_counts_once_per_shop(self):
        bots = [self.site("s%d" % i, [A]) for i in range(10)]
        act = FakeActivity([now_sms("87", SMS_A)])
        run_loop(act, self.cfg(*bots))
        self.assertEqual(self.posts, [])
        self.assertEqual(len(act.rows), 10)
        self.assertEqual({r[4] for r in act.rows}, {e.ST_REVIEW})

    def test_legacy_shop_sender_still_works_without_cards(self):
        act = FakeActivity([now_sms("88", SMS_NONE, sender="Saman")])
        legacy = self.site("old", [], sms_sender="Saman", sms_sample="500,000+\n1405/9/14-16:03\nمانده:924,473")
        run_loop(act, self.cfg(legacy, self.site("s2", [A])))
        self.assertEqual(len(self.posts), 1)
        self.assertIn("old.example.com", self.posts[0][0])
        self.assertEqual([r[4] for r in act.rows], [e.ST_CONFIRMED])

    def test_wire_payload_has_no_card_ids_or_full_account(self):
        acc = dict(B, account_number="0123.4567.8901.2001")
        act = FakeActivity([now_sms("89", SMS_B)])
        run_loop(act, self.cfg(self.site("s2", [acc])))
        self.assertEqual(len(self.posts), 1)
        text = repr(self.posts[0][1])
        self.assertNotIn("0123", text)
        self.assertNotIn("c2", text)


class SharedPipeline(unittest.TestCase):
    SECRET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"

    def setUp(self):
        e._used_sms_ids.clear()
        self.orig = (e.post_signed_json_body, e.VITRIN_SMS_SECONDS)
        e.VITRIN_SMS_SECONDS = 0.2
        self.posts = []
        e.post_signed_json_body = lambda url, token, payload, **kw: (
            self.posts.append(payload) or (200, {"ok": True, "event": "payment", "result": "paid", "order_id": 4}, None))

    def tearDown(self):
        e.post_signed_json_body, e.VITRIN_SMS_SECONDS = self.orig
        e._used_sms_ids.clear()

    def shop(self, sid, cards):
        return {"id": sid, "kind": "vitrin", "name": "سایت " + sid,
                "api_url": "https://%s.example.com/wp-json/viracard/v1/hook" % sid,
                "api_token": "token", "cards": cards,
                "dest": {"kind": "wc", "store": "W7K2", "secret": self.SECRET, "mac_len": 8, "line_primary": "50001234",
                         "deliver": "both", "vp1_enabled": True, "vp1_always": True}}

    def test_shared_card_sends_no_payment_and_no_vp1_sms(self):
        act = FakeActivity([now_sms("91", SMS_A)])
        cfg = {"bots": [self.shop("p1", [A]), self.shop("p2", [A])],
               "channels": {"telegram": {"enabled": False}, "bale": {"enabled": False}}}
        run_loop(act, cfg, seconds=1.5)
        self.assertEqual(self.posts, [])
        self.assertEqual(act.sms, [])
        self.assertIn("91", e._used_sms_ids)
        self.assertEqual(sorted(r[4] for r in act.rows if r[3] == "91"), [e.ST_REVIEW, e.ST_REVIEW])

    def test_single_owner_pipeline_is_unchanged(self):
        act = FakeActivity([now_sms("92", SMS_B)])
        cfg = {"bots": [self.shop("p1", [A]), self.shop("p2", [B])],
               "channels": {"telegram": {"enabled": False}, "bale": {"enabled": False}}}
        run_loop(act, cfg, seconds=1.5)
        self.assertEqual(len(self.posts), 1, act.logs)
        self.assertEqual(act.rows[-1][4], e.ST_CONFIRMED)
        self.assertEqual(act.rows[-1][0], "سایت p2")


if __name__ == "__main__":
    unittest.main()
