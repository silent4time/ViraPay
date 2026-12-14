"""Buy and renew a license through the Pro shop webhook."""
import hashlib, hmac, json, os, tempfile, time, unittest

from cryptography.hazmat.primitives.asymmetric import ec

import server

SHOP = "shop-token-for-tests-32chars"
DEVICE = hashlib.sha256(b"phone").hexdigest()
CARD = "6037991234567890"


def sign(body: bytes, ts="1700000000", eid="ab" * 16):
    mac = hmac.new(SHOP.encode(), f"{ts}.{eid}.".encode() + body, hashlib.sha256).hexdigest()
    return {
        "X-ViraPay-Timestamp": ts,
        "X-ViraPay-Id": eid,
        "X-ViraPay-Signature": "sha256=" + mac,
        "Content-Type": "application/json",
    }


class LicenseTradeTests(unittest.TestCase):
    def setUp(self):
        self.priv = ec.generate_private_key(ec.SECP256R1())
        self.db = tempfile.mktemp(suffix=".db")
        app = server.create_app(self.db, self.priv, "adm", shop_token=SHOP, github=None, link_secret=b"s" * 32)
        self.c = app.test_client()

    def desk(self):
        r = self.c.post("/license/desk", json={"number": CARD, "holder": "ویراپی"},
                        headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(r.status_code, 200)

    def test_plans_match_the_app_catalog(self):
        self.assertEqual(list(server.LICENSE_PLANS), [(1, 5_000_000), (3, 12_000_000), (6, 20_000_000), (12, 35_000_000)])

    def test_order_needs_a_published_card(self):
        r = self.c.post("/license/order", json={"device": DEVICE, "months": 1})
        self.assertEqual(r.status_code, 409)

    def test_payment_sms_time_starts_the_license(self):
        self.desk()
        opened = self.c.post("/license/order", json={"device": DEVICE, "months": 1}).get_json()
        self.assertEqual(opened["rial"], 5_000_000)
        self.assertEqual(opened["card"], CARD)
        sms_at = int(time.time()) + 5
        body = json.dumps({
            "event": "payment", "source": "virapay", "store": "Demo",
            "rial": 5000000, "toman": 500000, "sms_id": "sms-1",
            "sender": "3000xxxx", "card_last4": "7890", "occurred_at": sms_at,
        }, separators=(",", ":")).encode()
        paid = self.c.post("/license/hook", data=body, headers=sign(body, ts=str(int(time.time()))))
        self.assertEqual(paid.status_code, 200)
        self.assertEqual(paid.get_json()["result"], "confirmed")
        st = self.c.get("/license/order", query_string={"device": DEVICE, "id": opened["order_id"]}).get_json()
        self.assertEqual(st["state"], "confirmed")
        self.assertEqual(st["exp"], sms_at + 30 * 86400)
        again = self.c.post("/license/hook", data=body, headers=sign(body, ts=str(int(time.time())), eid="cd" * 16))
        self.assertEqual(again.get_json()["result"], "confirmed")

    def test_order_window_is_thirty_minutes(self):
        self.assertEqual(server.LICENSE_ORDER_TTL, 30 * 60)

    def test_two_open_orders_of_the_same_amount_wait_for_the_manager(self):
        self.desk()
        other = hashlib.sha256(b"other").hexdigest()
        first = self.c.post("/license/order", json={"device": DEVICE, "months": 1}).get_json()
        second = self.c.post("/license/order", json={"device": other, "months": 1})
        self.assertEqual(second.status_code, 200)
        second = second.get_json()
        sms_at = int(time.time()) + 5
        body = json.dumps({
            "event": "payment", "rial": 5000000, "sms_id": "sms-same", "occurred_at": sms_at,
        }, separators=(",", ":")).encode()
        paid = self.c.post("/license/hook", data=body, headers=sign(body, ts=str(int(time.time()))))
        self.assertEqual(paid.status_code, 200)
        payload = paid.get_json()
        self.assertEqual(payload["result"], "review")
        self.assertEqual({row["id"] for row in payload["orders"]}, {first["order_id"], second["order_id"]})
        still = self.c.get("/license/order", query_string={"device": DEVICE, "id": first["order_id"]}).get_json()
        self.assertEqual(still["state"], "review")
        denied = self.c.post("/license/settle", json={
            "order_id": first["order_id"], "sms_id": "sms-same", "occurred_at": sms_at,
        })
        self.assertEqual(denied.status_code, 403)
        settled = self.c.post("/license/settle", json={
            "order_id": first["order_id"], "sms_id": "sms-same", "occurred_at": sms_at,
        }, headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(settled.status_code, 200)
        done = self.c.get("/license/order", query_string={"device": DEVICE, "id": first["order_id"]}).get_json()
        self.assertEqual(done["state"], "confirmed")
        self.assertEqual(done["exp"], sms_at + 30 * 86400)
        other_still = self.c.get("/license/order", query_string={"device": other, "id": second["order_id"]}).get_json()
        self.assertEqual(other_still["state"], "review")
        reused = self.c.post("/license/settle", json={
            "order_id": second["order_id"], "sms_id": "sms-same", "occurred_at": sms_at,
        }, headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(reused.status_code, 409)

    def test_a_late_order_waits_for_the_manager_instead_of_expiring(self):
        self.desk()
        opened = self.c.post("/license/order", json={"device": DEVICE, "months": 1}).get_json()
        import sqlite3
        con = sqlite3.connect(self.db)
        con.execute("UPDATE license_orders SET created_at=? WHERE id=?", (int(time.time()) - 31 * 60, opened["order_id"]))
        con.commit()
        st = self.c.get("/license/order", query_string={"device": DEVICE, "id": opened["order_id"]}).get_json()
        self.assertEqual(st["state"], "review")
        sms_at = int(time.time()) + 5
        body = json.dumps({"event": "payment", "rial": 5000000, "sms_id": "sms-late", "occurred_at": sms_at},
                          separators=(",", ":")).encode()
        missed = self.c.post("/license/hook", data=body, headers=sign(body, ts=str(int(time.time()))))
        self.assertEqual(missed.get_json()["result"], "no_invoice")
        settled = self.c.post("/license/settle", json={
            "order_id": opened["order_id"], "sms_id": "mgr-late", "occurred_at": int(time.time()) - 31 * 60,
        }, headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(settled.status_code, 200)
        done = self.c.get("/license/order", query_string={"device": DEVICE, "id": opened["order_id"]}).get_json()
        self.assertEqual(done["state"], "confirmed")

    def test_manager_can_reject(self):
        self.desk()
        opened = self.c.post("/license/order", json={"device": DEVICE, "months": 1}).get_json()
        denied = self.c.post("/license/reject", json={"order_id": opened["order_id"]})
        self.assertEqual(denied.status_code, 403)
        rejected = self.c.post("/license/reject", json={"order_id": opened["order_id"]},
                               headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(rejected.get_json()["result"], "rejected")
        st = self.c.get("/license/order", query_string={"device": DEVICE, "id": opened["order_id"]}).get_json()
        self.assertEqual(st["state"], "rejected")

    def test_pro_prices_replace_the_defaults(self):
        denied = self.c.post("/license/prices", json={"plans": [{"months": 1, "rial": 9000000}]})
        self.assertEqual(denied.status_code, 403)
        saved = self.c.post("/license/prices", json={"plans": [
            {"months": 1, "rial": 9000000}, {"months": 3, "rial": 20000000},
        ]}, headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(saved.status_code, 200)
        plans = {row["months"]: row["rial"] for row in self.c.get("/license/plans").get_json()["plans"]}
        self.assertEqual(plans[1], 9000000)
        self.assertEqual(plans[3], 20000000)
        self.assertEqual(plans[6], 20000000)
        self.desk()
        opened = self.c.post("/license/order", json={"device": DEVICE, "months": 1}).get_json()
        self.assertEqual(opened["rial"], 9000000)

    def test_support_message_is_limited_masked_and_ticketed(self):
        import base64
        body = {
            "device": DEVICE,
            "text": "رسید را فرستادم 6037991234567890",
            "logs": "واریز به کارت 6037991234567890 مبلغ 5000000",
            "license_note": "فعال",
            "filename": "رسید.jpg",
            "file_b64": base64.b64encode(b"jpeg").decode(),
        }
        first = self.c.post("/support/message", json=body)
        self.assertEqual(first.status_code, 200)
        self.assertTrue(first.get_json()["ticket"].startswith("VP-"))
        stored = first.get_json()["ticket"]
        inbox = self.c.get("/support/inbox", headers={"Authorization": "Bearer " + SHOP}).get_json()["messages"]
        self.assertEqual(inbox[0]["ticket"], stored)
        self.assertNotIn("6037991234567890", inbox[0]["text"])
        self.assertNotIn("6037991234567890", inbox[0]["logs"])
        self.assertTrue(inbox[0]["has_file"])
        for i in range(4):
            again = dict(body, text="پیام %d" % i)
            self.assertEqual(self.c.post("/support/message", json=again).status_code, 200)
        self.assertEqual(self.c.post("/support/message", json=dict(body, text="ششم")).status_code, 429)
        huge = dict(body, text="بزرگ", file_b64=base64.b64encode(b"x" * (2 * 1024 * 1024 + 1)).decode())
        self.assertEqual(self.c.post("/support/message", json=huge).status_code, 400)
        reply = self.c.post("/support/reply", json={"ticket": stored, "text": "رسید دیده شد"},
                            headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(reply.status_code, 200)
        cast = self.c.post("/support/broadcast", json={"text": "اطلاع همگانی"},
                           headers={"Authorization": "Bearer " + SHOP})
        self.assertEqual(cast.status_code, 200)
        notes = self.c.get("/support/inbox", headers={"Authorization": "Bearer " + SHOP}).get_json()["replies"]
        self.assertEqual({n["ticket"] for n in notes}, {stored, "*"})

    def test_renewal_adds_months_to_the_current_expiry(self):
        self.desk()
        first = self.c.post("/license/order", json={"device": DEVICE, "months": 1}).get_json()
        sms_at = int(time.time()) + 5
        body = json.dumps({"event": "payment", "rial": 5000000, "sms_id": "sms-a", "occurred_at": sms_at},
                          separators=(",", ":")).encode()
        self.c.post("/license/hook", data=body, headers=sign(body, ts=str(int(time.time()))))
        token = self.c.get("/license/order", query_string={"device": DEVICE, "id": first["order_id"]}).get_json()["token"]
        second = self.c.post("/license/order", json={"device": DEVICE, "months": 1, "token": token}).get_json()
        sms2 = int(time.time()) + 5
        body2 = json.dumps({"event": "payment", "rial": 5000000, "sms_id": "sms-b", "occurred_at": sms2},
                           separators=(",", ":")).encode()
        self.c.post("/license/hook", data=body2, headers=sign(body2, ts=str(sms2), eid="ef" * 16))
        st = self.c.get("/license/order", query_string={"device": DEVICE, "id": second["order_id"]}).get_json()
        self.assertEqual(st["exp"], (sms_at + 30 * 86400) + 30 * 86400)

    def test_beta_channel_needs_the_shop_token_and_a_pro_apk(self):
        rel = {
            "tag_name": "pro-v2.5.0-beta1", "draft": True, "prerelease": False, "body": "",
            "assets": [{"id": 9, "name": "ViraPayPro-2.5.0-beta1.apk", "size": 10, "digest": "sha256:" + "ab" * 32}],
        }
        stable = {
            "tag_name": "v2.4.1", "draft": False, "prerelease": False, "body": "",
            "assets": [{"id": 8, "name": "ViraPay-2.4.1.apk", "size": 10, "digest": "sha256:" + "cd" * 32}],
        }

        class GH:
            def latest(self):
                return stable

            def recent(self):
                return [rel, stable]

            def open_asset(self, asset_id):
                raise AssertionError(asset_id)

        app = server.create_app(self.db, self.priv, "adm", shop_token=SHOP, github=GH(), link_secret=b"s" * 32)
        c = app.test_client()
        dev = hashlib.sha256(b"pro").hexdigest()
        denied = c.get("/update/latest", headers={"X-Device": dev, "X-Update-Channel": "beta"})
        self.assertEqual(denied.status_code, 403)
        ok = c.get("/update/latest", headers={
            "X-Device": dev, "X-Update-Channel": "beta", "Authorization": "Bearer " + SHOP,
        })
        self.assertEqual(ok.status_code, 200)
        self.assertEqual(ok.get_json()["name"], "ViraPayPro-2.5.0-beta1.apk")
        self.assertTrue(server.pick_release(rel) is None)
        self.assertTrue(server.pick_release(rel, allow_prerelease=True, pro=True)["version"] == "2.5.0-beta1")


if __name__ == "__main__":
    unittest.main()
