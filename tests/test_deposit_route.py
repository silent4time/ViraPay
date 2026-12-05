"""Deposit route for automatic confirmation: SMS filter, bank/last-4, VP1 build, virabot API policy, outbox.

Run:  python3 -m unittest discover -s tests -v
"""
import json, os, sys, tempfile, threading, time, types, unittest

for name in ("telethon", "telethon.errors"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["telethon"].TelegramClient = object
sys.modules["telethon"].events = object
sys.modules["telethon.errors"].SessionPasswordNeededError = Exception
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import deposit_route as dr  # noqa: E402
import virapay_engine as e  # noqa: E402
import vp1  # noqa: E402

S1 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"
PLUS = {"plus": True, "word": None}
WORD = {"plus": False, "word": "واریز"}


def dest(**kw):
    raw = {"kind": "bot", "store": "B9QX", "secret": S1, "mac_len": 8, "api": "https://bot.example.com/deposit_api.php",
           "token": "vbdep_" + "0" * 32, "line_primary": "500012345678", "line_backup": "", "deliver": "both",
           "vp1_enabled": True}
    raw.update(kw)
    return dr.clean_destination(raw)


class SensitiveFilter(unittest.TestCase):
    def test_otp_and_password_never_leave(self):
        for body in (
            "رمز پویا: 482913 مبلغ 1,000,000 ریال",
            "رمز دوم شما 12345678",
            "کد تایید شما 55821 است",
            "کد تأیید ورود: ۶۴۲۸۱",
            "کد یکبار مصرف 99182",
            "Your OTP is 552188",
            "CVV2 card 123",
            "password: 1122",
            "بانک ملت\n512833",                      # bare 6-digit code, no deposit word
            "واریز +5,000,000 رمز: 1234",             # contains رمز ⇒ dropped even if it looks like a deposit
        ):
            with self.subTest(body):
                self.assertTrue(dr.is_sensitive_sms(body))
                self.assertIsNone(dr.deposit_rial(body, PLUS, e.extract_deposit_rial))

    def test_real_deposits_pass(self):
        cases = [
            ("واریز به کارت 6037****7890 مبلغ +1,500,000 شماره پیگیری: 458219", PLUS, 1_500_000),
            ("حساب 1234567\n+5,000,000\nمانده 12,000,000", PLUS, 5_000_000),
            ("مبلغ 2,500,000 ریال به حساب شما واریز شد کد پیگیری 778812", WORD, 2_500_000),
            ("واریز +۲٬۰۰۰٬۰۰۰ مانده ۹٬۰۰۰٬۰۰۰", PLUS, 2_000_000),
            ("4047xxxxxxxxxx2001\n500,000+\n1405/9/14-16:03\nمانده:924,473", PLUS, 500_000),
            ("4047123456782001\n500,000+\n1405/9/14-16:03\nمانده:924,473", WORD, 500_000),
            ("4047xxxxxxxxxx2001\n۵۰۰٬۰۰۰+\n۱۴۰۵/۹/۱۴-۱۶:۰۳\nمانده:۹۲۴٬۴۷۳", e.build_rule(""), 500_000),
        ]
        for body, rule, rial in cases:
            with self.subTest(body):
                self.assertFalse(dr.is_sensitive_sms(body))
                self.assertEqual(dr.deposit_rial(body, rule, e.extract_deposit_rial), rial)

    def test_withdrawals_not_forwarded(self):
        self.assertIsNone(dr.deposit_rial("برداشت -5,000,000 مانده 1,000", PLUS, e.extract_deposit_rial))
        self.assertIsNone(dr.deposit_rial("2,500,000 ریال برداشت شد", WORD, e.extract_deposit_rial))
        self.assertIsNone(dr.deposit_rial(
            "4047xxxxxxxxxx2001\n500,000-\n1405/9/14-16:03\nمانده:924,473", PLUS, e.extract_deposit_rial))

    def test_tiny_amount_rejected(self):
        self.assertIsNone(dr.deposit_rial("واریز +900", PLUS, e.extract_deposit_rial))


class SafeFreshDeposits(unittest.TestCase):
    def setUp(self):
        e._used_sms_ids.clear()

    def test_only_whitelisted_sender_and_never_body(self):
        now_ms = int(time.time() * 1000)

        class Act:
            def getSmsInboxJson(self_inner):
                return json.dumps([
                    {"id": "1", "sender": "BankMellat", "body": "واریز +1,000,000 کارت 6104****1111", "date": now_ms - 1000},
                    {"id": "2", "sender": "BankMellat", "body": "رمز پویا 445566 خرید 1,000,000", "date": now_ms - 1000},
                    {"id": "3", "sender": "Other", "body": "واریز +3,000,000", "date": now_ms - 1000},
                    {"id": "4", "sender": "BankMellat", "body": "واریز +7,000,000", "date": now_ms - 40 * 60000},
                ])
        out = e.safe_fresh_deposits(Act(), "mellat", PLUS, now_ms)
        self.assertEqual([d["sms_id"] for d in out], ["1"])
        self.assertEqual(out[0]["ts"], (now_ms - 1000) // 1000)
        self.assertEqual(out[0]["card_last4s"], ["1111"])
        self.assertNotIn("body", out[0])


class BankAndLast4(unittest.TestCase):
    def test_bank_codes(self):
        self.assertEqual(dr.bank_code("Bank Mellat"), "MEL")
        self.assertEqual(dr.bank_code("بانک سامان"), "SAM")
        self.assertEqual(dr.bank_code("+98700717", "6037991234567890"), "MLI")
        self.assertEqual(dr.bank_code("98200", ""), "GEN")

    def test_bank_codes_iran_bins(self):
        self.assertEqual(dr.bank_code("", "6063731313090012"), "MEH")
        self.assertEqual(dr.bank_code("مهر ایران", ""), "MEH")
        self.assertEqual(dr.bank_code("", "5041721205119325"), "RES")
        self.assertEqual(dr.bank_code("", "6274120000000000"), "ENB")
        self.assertEqual(dr.bank_code("", "6273810000000000"), "SEP")
        self.assertEqual(dr.bank_code("انصار", ""), "SEP")
        self.assertEqual(dr.bank_code("", "6393700000000000"), "SEP")
        self.assertEqual(dr.bank_code("مهر اقتصاد", ""), "SEP")
        self.assertEqual(dr.bank_code("", "5058010000000000"), "SEP")
        self.assertEqual(dr.bank_code("", "5076770000000000"), "MLI")
        self.assertEqual(dr.bank_code("", "5057850000000000"), "IZA")
        self.assertEqual(dr.bank_code("توسعه صادرات", ""), "TEX")
        self.assertEqual(dr.bank_code("صادرات", ""), "SAD")
        self.assertEqual(dr.bank_code("", "1111111111111111", "رسالت"), "RES")
        self.assertEqual(dr.bank_code("", "6063731313090012", "حساب فروشگاه"), "MEH")

    def test_dest_last4_precedence(self):
        # 1. configured card printed in the SMS
        self.assertEqual(dr.pick_dest_last4(["1111", "2222"], ["6104330000001111", "6104330000003333"]), "1111")
        # 2. single configured card for this sender ⇒ that card, even if only the payer is printed
        self.assertEqual(dr.pick_dest_last4(["9999"], ["6104330000001111"]), "1111")
        # 3. two cards of the same bank, none printed ⇒ unknown ("-"), never the first card
        self.assertEqual(dr.pick_dest_last4(["9999"], ["6104330000001111", "6104330000003333"]), "")
        # never the payer
        self.assertEqual(dr.pick_dest_last4(["9999"], []), "")

    def test_payer_last4(self):
        self.assertEqual(dr.payer_last4(["1111", "9999"], "1111", ["6104330000001111"]), "9999")
        self.assertEqual(dr.payer_last4(["1111"], "1111", ["6104330000001111"]), "")


class Destination(unittest.TestCase):
    def test_vp1_needs_secret_and_line(self):
        d = dest(line_primary="")
        self.assertEqual(d["deliver"], "https")
        self.assertEqual(d["secret"], "")
        d = dest(secret="short")
        self.assertEqual(d["deliver"], "https")
        d = dest(vp1_enabled=False)
        self.assertEqual(d["deliver"], "https")
        self.assertEqual(dest()["deliver"], "both")
        self.assertIsNone(dr.clean_destination({"kind": "x", "store": "B9QX"}))
        self.assertIsNone(dr.clean_destination({"kind": "bot", "store": "b9-q"}))


class BuildVp1(unittest.TestCase):
    def test_matches_vector(self):
        with open(os.path.join(os.path.dirname(__file__), "fixtures", "vp1_vectors.json"), encoding="utf-8") as f:
            c = [x for x in json.load(f)["vp1"] if x["name"] == "wc-store"][0]
        d = dr.clean_destination({"kind": "wc", "store": c["store"], "secret": c["secret"], "mac_len": 8,
                                  "line_primary": "500012345678", "deliver": "vp1", "vp1_enabled": True})
        self.assertEqual(dr.build_vp1(d, c["rial"], c["ts"], c["bank"], c["last4"], c["nonce"]), c["sms"])

    def test_invalid_fields(self):
        d = dest()
        self.assertIsNone(dr.build_vp1(d, 999, 1796450000, "MEL", ""))         # < 1000 rial
        self.assertIsNone(dr.build_vp1(d, 1000, 123, "MEL", ""))               # ts not 10 digits
        txt = dr.build_vp1(d, 1000, 1796450000, "mel!", "12")                  # bad bank/last4 sanitized
        self.assertRegex(txt, r"^VP1 B9QX 1000 1796450000 GEN - [A-Z2-7]{4} [A-Z2-7]{8}$")

    def test_test_ping(self):
        txt = dr.build_test_ping(dest(), now=1796450000)
        p = vp1.parse(txt)
        self.assertEqual((p["bank"], p["rial"], p["last4"]), ("TST", 1000, ""))
        self.assertEqual(vp1.mac(S1, "B9QX", 1000, 1796450000, "TST", "", p["nonce"]), p["mac"])
        self.assertLessEqual(len(txt), 160)


class UiHelpers(unittest.TestCase):
    def test_test_ping_text_from_destination_json(self):
        d = {"kind": "bot", "store": "B9QX", "secret": S1, "mac_len": 10, "token": "x" * 20}
        txt = dr.test_ping_text(json.dumps(d), now=1796450000)
        p = vp1.parse(txt)
        self.assertEqual((p["store"], p["bank"], len(p["mac"])), ("B9QX", "TST", 10))
        self.assertEqual(dr.test_ping_text("{bad"), "")
        self.assertEqual(dr.test_ping_text(json.dumps(dict(d, secret="short"))), "")

    def test_probe_destination_never_returns_secrets(self):
        orig = e.post_signed_json_body
        try:
            e.post_signed_json_body = lambda url, token, payload, **kw: (
                200, {"ok": True, "store": "B9QX", "auto_confirm_active": True,
                      "capabilities": ["confirm_by_deposit"], "last_vp1_ping": 1796450000, "server_time": 1796450042}, None)
            out = e.probe_destination(json.dumps({"kind": "bot", "store": "B9QX", "secret": S1,
                                                  "api": "https://b/deposit_api.php", "token": "vbdep_" + "1" * 32}), "2.1.0")
        finally:
            e.post_signed_json_body = orig
        o = json.loads(out)
        self.assertEqual((o["ok"], o["mode"], o["server_time"] - o["last_vp1_ping"]), (True, "deposit", 42))
        self.assertNotIn(S1, out)
        self.assertNotIn("vbdep_", out)


class ApiPolicy(unittest.TestCase):
    def test_urls(self):
        self.assertEqual(dr.api_action_url("https://b/deposit_api.php", "ping"), "https://b/deposit_api.php?action=ping")
        self.assertEqual(dr.api_action_url("https://b/x.php?k=1", "ping"), "https://b/x.php?k=1&action=ping")

    def test_confirm_body(self):
        d = dest()
        row = {"sms_id": "4821", "rial": 2000000, "ts": 1796450000, "bank": "MEL", "sender": "Bank Mellat",
               "dest_last4": "6037", "payer_last4": "12", "tracking": "ab-12 34"}
        body = dr.confirm_body(d, row, "a1b2c3d4e5")
        self.assertEqual(body, {"store": "B9QX", "transport": "https", "sms_id": "4821", "rial": 2000000,
                                "occurred_at": 1796450000, "bank": "MEL", "sender": "Bank Mellat",
                                "dest_last4": "6037", "tracking": "ab1234", "id_order": "a1b2c3d4e5"})
        self.assertNotIn("id_order", dr.confirm_body(d, row, "NOTHEX!!"))

    def test_decide_mode(self):
        ok = {"ok": True, "api": 1, "store": "B9QX", "auto_confirm_active": True,
              "capabilities": ["confirm_by_deposit", "list_pending"]}
        self.assertEqual(dr.decide_mode("legacy", 200, ok, None, "B9QX")[0], "deposit")
        self.assertEqual(dr.decide_mode("legacy", 200, dict(ok, auto_confirm_active=False), None, "B9QX")[0], "legacy")
        self.assertEqual(dr.decide_mode("deposit", 200, dict(ok, store="B000"), None, "B9QX")[0], "legacy")
        self.assertEqual(dr.decide_mode("deposit", 404, None, None, "B9QX")[0], "legacy")      # old virabot
        self.assertEqual(dr.decide_mode("deposit", 403, {"ok": False, "error": "disabled"}, None, "B9QX")[0], "legacy")
        # never switch to deposit on a failed probe, keep the last known mode
        self.assertEqual(dr.decide_mode("legacy", None, None, "timeout", "B9QX"), ("legacy", {"unknown": True}))
        self.assertEqual(dr.decide_mode("deposit", 503, None, None, "B9QX")[0], "deposit")
        self.assertEqual(dr.decide_mode("legacy", 503, None, None, "B9QX")[0], "legacy")

    def test_confirm_outcome(self):
        self.assertEqual(dr.confirm_outcome(200, {"ok": True}, None, 1), ("done", 0))
        self.assertEqual(dr.confirm_outcome(401, None, None, 1), ("auth", 180))
        self.assertEqual(dr.confirm_outcome(403, {"error": "disabled"}, None, 1), ("legacy", 0))
        self.assertEqual(dr.confirm_outcome(403, {"error": "store"}, None, 1)[0], "auth")
        self.assertEqual(dr.confirm_outcome(404, None, None, 1), ("legacy", 0))
        self.assertEqual(dr.confirm_outcome(400, None, None, 1)[0], "retry")
        self.assertEqual(dr.confirm_outcome(400, None, None, 3), ("poison", 0))
        self.assertEqual(dr.confirm_outcome(429, None, None, 1), ("retry", 15))
        self.assertEqual(dr.confirm_outcome(None, None, "boom", 9), ("retry", 300))

    def test_ts_problem(self):
        now = 1796450000
        self.assertEqual(dr.CATCH_UP_SECONDS, 1800)
        self.assertEqual(dr.MAX_AGE_SECONDS, 1800)
        self.assertEqual(e.SMS_MAX_AGE_MS, 1800 * 1000)
        self.assertIsNone(dr.ts_problem(now - 10, now))
        self.assertIsNone(dr.ts_problem(now - 1800, now))
        self.assertEqual(dr.ts_problem(now - 1801, now), "stale")
        self.assertEqual(dr.ts_problem(now - 86401, now), "stale")
        self.assertEqual(dr.ts_problem(now + 301, now), "future")
        self.assertEqual(dr.ts_problem(0, now), "no_time")


class Plan(unittest.TestCase):
    def test_deliver_modes(self):
        now = 1000.0
        row = {"first_at": now, "https": "", "vp1": ""}
        wc_both = dict(dest(kind="wc"), kind="wc")
        self.assertEqual(dr.plan(row, wc_both, [], now), ["https"])            # VP1 waits 60 s for HTTPS
        self.assertEqual(dr.plan(row, wc_both, [], now + 60), ["https", "vp1"])
        self.assertEqual(dr.plan(row, dict(wc_both, vp1_always=True), [], now), ["https", "vp1"])
        self.assertEqual(dr.plan(row, dict(wc_both, deliver="vp1"), [], now), ["vp1"])
        self.assertEqual(dr.plan(row, dict(wc_both, deliver="https"), [], now + 999), ["https"])

    def test_bot_degrades_to_https_without_panel_capability(self):
        row = {"first_at": 0, "https": "", "vp1": ""}
        self.assertEqual(dr.plan(row, dest(deliver="vp1"), ["confirm_by_deposit"], 100), ["https"])
        self.assertEqual(dr.plan(row, dest(deliver="vp1"), ["confirm_by_deposit", "vp1_panel"], 100), ["vp1"])

    def test_backoff_respected_and_finished(self):
        row = {"first_at": 0, "https": "", "vp1": "", "next_https": 500}
        self.assertEqual(dr.plan(row, dest(deliver="https"), [], 100), [])
        self.assertTrue(dr.row_finished({"https": "done"}))
        self.assertTrue(dr.row_finished({"vp1": "sent"}))
        self.assertFalse(dr.row_finished({"https": "", "vp1": "failed"}))


class OutboxTests(unittest.TestCase):
    def test_dedup_key_is_transport_independent_and_persisted(self):
        tmp = tempfile.mkdtemp()
        ob = dr.Outbox(tmp)
        d = dest()
        dep = {"sms_id": "7", "rial": 2500000, "ts": 1796450123, "bank": "MLI"}
        row = ob.add("shop1", d, dep, 10.0)
        self.assertEqual(row["key"], "d:B9QX:2500000:1796450123")
        self.assertIsNone(ob.add("shop1", d, dict(dep, sms_id="8"), 11.0))   # same deposit re-read
        ob.save()
        again = dr.Outbox(tmp)
        self.assertIn("d:B9QX:2500000:1796450123", again.rows)

    def test_vp1_caps(self):
        ob = dr.Outbox(None)
        now = 100000.0
        self.assertEqual(ob.vp1_allowed("k1", now), (True, ""))
        ob.note_vp1_attempt(now)
        ob.note_vp1_sent("k1", now)
        self.assertEqual(ob.vp1_allowed("k1", now + 100), (False, "sent_before"))
        self.assertEqual(ob.vp1_allowed("k2", now + 1), (False, "gap"))
        self.assertEqual(ob.vp1_allowed("k2", now + 3), (True, ""))
        ob.vp1_times = [now - i * 10 for i in range(60)]
        self.assertEqual(ob.vp1_allowed("k3", now + 5), (False, "hour"))
        ob.vp1_times = [now - 3600 - i * 10 for i in range(300)]
        self.assertEqual(ob.vp1_allowed("k3", now + 5), (False, "day"))
        self.assertEqual(ob.vp1_allowed("k3", now + 5, per_day=1000), (True, ""))

    def test_prune(self):
        ob = dr.Outbox(None)
        d = dest()
        old = ob.add("s", d, {"sms_id": "1", "rial": 1000, "ts": 1796450000}, 0.0)
        old["state"] = "done"
        ob.sent_keys["x"] = 0.0
        ob.prune(15 * 86400.0)
        self.assertEqual(ob.rows, {})
        self.assertEqual(ob.sent_keys, {})


class AtomicWrite(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.path = os.path.join(self.dir, "deposit_outbox.json")

    def test_outbox_save_then_load(self):
        ob = dr.Outbox(self.dir)
        d = dest()
        ob.add("shop1", d, {"sms_id": "7", "rial": 2500000, "ts": 1796450123, "bank": "MLI"}, 10.0)
        ob.save()
        again = dr.Outbox(self.dir)
        self.assertIn("d:B9QX:2500000:1796450123", again.rows)

    def test_failed_write_keeps_previous_complete_file(self):
        dr.atomic_write_json(self.path, {"ok": 1})
        orig = json.dump

        def boom(obj, f, **kw):
            f.write("{{{not-json")
            f.flush()
            raise OSError("disk full")

        try:
            json.dump = boom
            with self.assertRaises(OSError):
                dr.atomic_write_json(self.path, {"ok": 2})
        finally:
            json.dump = orig
        with open(self.path, encoding="utf-8") as f:
            self.assertEqual(json.load(f), {"ok": 1})
        leftovers = [n for n in os.listdir(self.dir) if ".tmp" in n]
        self.assertEqual(leftovers, [])

    def test_load_ignores_leftover_tmp(self):
        ob = dr.Outbox(self.dir)
        ob.add("shop1", dest(), {"sms_id": "7", "rial": 1000, "ts": 1796450000}, 10.0)
        ob.save()
        with open(self.path + ".tmp", "w", encoding="utf-8") as f:
            f.write("NOT JSON {{{")
        again = dr.Outbox(self.dir)
        self.assertIn("d:B9QX:1000:1796450000", again.rows)

    def test_concurrent_writers_leave_valid_json(self):
        dr.atomic_write_json(self.path, {"n": -1})
        errors = []

        def writer(n):
            try:
                for i in range(40):
                    dr.atomic_write_json(self.path, {"n": n, "i": i})
            except Exception as ex:
                errors.append(ex)

        threads = [threading.Thread(target=writer, args=(n,)) for n in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertFalse(errors)
        with open(self.path, encoding="utf-8") as f:
            data = json.load(f)
        self.assertIn(data["n"], (0, 1, 2, 3))
        self.assertIn("i", data)




if __name__ == "__main__":
    unittest.main()
