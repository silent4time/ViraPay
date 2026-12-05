"""VP1 encoder and signing, checked against the SPEC test vectors (tests/fixtures/vp1_vectors.json).

Run:  python3 -m unittest discover -s tests -v
"""
import hashlib, json, os, re, sys, types, unittest

for name in ("telethon", "telethon.errors"):
    sys.modules.setdefault(name, types.ModuleType(name))
sys.modules["telethon"].TelegramClient = object
sys.modules["telethon"].events = object
sys.modules["telethon.errors"].SessionPasswordNeededError = Exception
HERE = os.path.dirname(__file__)
PY = os.path.join(HERE, "..", "app", "src", "main", "python")
sys.path.insert(0, PY)
import vp1  # noqa: E402
import virapay_engine as e  # noqa: E402

VECTORS_PATH = os.path.join(HERE, "fixtures", "vp1_vectors.json")
V = json.load(open(VECTORS_PATH, encoding="utf-8"))

# SPEC Appendix G pins: the shared files must stay byte-identical to the SPEC's ref/.
PINS = {
    os.path.join(PY, "vp1.py"): "7c7dace4c2624115014d8260a49eb70a616a15691dfd79cca74663faf1eb7703",
    VECTORS_PATH: "18756ea81fc7552ea06f959d3eabdcab47c2ecdcb06f079859f5653fc29bfe90",
}


class Pins(unittest.TestCase):
    def test_shared_files_pinned(self):
        for path, want in PINS.items():
            with open(path, "rb") as f:
                self.assertEqual(hashlib.sha256(f.read()).hexdigest(), want, path)


class Vectors(unittest.TestCase):
    def test_vp1_vectors(self):
        self.assertGreaterEqual(len(V["vp1"]), 5)
        for c in V["vp1"]:
            a = (c["store"], c["rial"], c["ts"], c["bank"], c["last4"], c["nonce"])
            with self.subTest(c["name"]):
                self.assertEqual(vp1.key(c["secret"]).hex(), c["key_hex"])
                self.assertEqual(vp1.canonical(*a), c["canonical"])
                self.assertEqual(vp1.mac(c["secret"], *a, length=c["mac_len"]), c["mac"])
                self.assertEqual(vp1.build(c["secret"], *a, length=c["mac_len"]), c["sms"])
                p = vp1.parse(c["sms"])
                self.assertTrue(p)
                self.assertEqual((p["rial"], p["last4"], p["mac"]), (c["rial"], c["last4"], c["mac"]))
                self.assertLessEqual(len(c["sms"]), 160)

    def test_legacy_vector_preserved(self):
        legacy = [c for c in V["vp1"] if c["name"] == "legacy-primitive"][0]
        self.assertEqual(legacy["mac"], "X6OJBRTE")

    def test_positive_parse_and_dedup(self):
        for c in V["verify_positive"]:
            with self.subTest(c["name"]):
                p = vp1.parse(c["sms"])
                self.assertIsNotNone(p)
                self.assertEqual(vp1.dedup_key(p["store"], p["rial"], p["ts"]), c["dedup_key"])

    def test_format_negatives_do_not_parse(self):
        for c in V["verify_negative"]:
            if c["expect"] != "format":
                continue
            with self.subTest(c["name"]):
                self.assertIsNone(vp1.parse(c["sms"]))

    def test_sign_vectors_with_engine(self):
        for s in V["sign"]:
            with self.subTest(s["name"]):
                got = e.virapay_sign(s["token"], s["timestamp"], s["id"], s["body"].encode("utf-8"))
                self.assertEqual(got, s["signature"])

    def test_shapes(self):
        self.assertRegex(vp1.new_secret(), r"^[A-Z2-7]{52}$")
        self.assertRegex(vp1.new_nonce(), r"^[A-Z2-7]{4}$")


class SignedPostBody(unittest.TestCase):
    """post_signed_json_body signs the exact bytes it sends (virabot vector of §3.2)."""

    def test_confirm_vector_on_the_wire(self):
        s = [x for x in V["sign"] if x["name"] == "virabot-confirm_by_deposit"][0]
        seen = {}

        class Resp:
            status = 200
            def __enter__(self): return self
            def __exit__(self, *a): return False
            def read(self, n=-1): return b'{"ok":true,"result":"stored","deposit_id":1}'

        def opener(req, timeout=15):
            seen["req"] = req
            return Resp()

        payload = json.loads(s["body"])
        status, body, err = e.post_signed_json_body(
            "https://bot.example.com/deposit_api.php?action=confirm_by_deposit", s["token"], payload,
            urlopen=opener, now=int(s["timestamp"]), event_id=s["id"])
        self.assertEqual((status, err), (200, None))
        self.assertEqual(body["result"], "stored")
        req = seen["req"]
        self.assertEqual(req.data, s["body"].encode("utf-8"))  # same serialization as the vector
        self.assertEqual(req.get_header("X-virapay-signature"), s["signature"])
        self.assertEqual(req.get_header("Authorization"), "Bearer " + s["token"])

    def test_http_error_body_is_parsed(self):
        import urllib.error, io
        def opener(req, timeout=15):
            raise urllib.error.HTTPError(req.full_url, 403, "x", {}, io.BytesIO(b'{"ok":false,"error":"disabled"}'))
        status, body, err = e.post_signed_json_body("https://h/x", "t" * 20, {}, urlopen=opener)
        self.assertEqual((status, body, err), (403, {"ok": False, "error": "disabled"}, None))

    def test_refuses_http_and_missing_token(self):
        self.assertEqual(e.post_signed_json_body("http://h/x", "t" * 20, {})[2], "bad_url")
        self.assertEqual(e.post_signed_json_body("https://h/x", "", {})[2], "no_token")


if __name__ == "__main__":
    unittest.main()
