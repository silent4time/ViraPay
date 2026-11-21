import hashlib, io, logging, os, tempfile, time, unittest
import urllib.error
from unittest import mock

from cryptography.hazmat.primitives.asymmetric import ec

import server

ADMIN = {"X-Admin-Token": "adm"}
SECRET = "ghp_SUPERSECRET_TOKEN_123"
APK = b"PK\x03\x04" + os.urandom(200000)


def dev(n):
    return hashlib.sha256(n.encode()).hexdigest()


def release(**kw):
    r = {"tag_name": "v1.9.8", "draft": False, "prerelease": False, "body": "تغییرات",
         "assets": [{"id": 1, "name": "notes.txt", "size": 3},
                    {"id": 77, "name": "ViraPay-1.9.8.apk", "size": len(APK),
                     "digest": "sha256:" + hashlib.sha256(APK).hexdigest().upper()}]}
    r.update(kw)
    return r


class FakeGitHub:
    def __init__(self, rel=None, fail=False):
        self.rel, self.fail, self.latest_calls = rel or release(), fail, 0

    def latest(self):
        self.latest_calls += 1
        if self.fail:
            raise urllib.error.URLError("https://api.github.com/?token=" + SECRET)
        return self.rel

    def open_asset(self, asset_id):
        assert asset_id == 77
        return io.BytesIO(APK)


class UpdateTests(unittest.TestCase):
    def make(self, gh=None, env=None):
        with mock.patch.dict(os.environ, env or {}):
            self.gh = gh or FakeGitHub()
            app = server.create_app(self.db, self.priv, "adm", github=self.gh, link_secret=b"s" * 32)
        return app.test_client()

    def setUp(self):
        self.priv = ec.generate_private_key(ec.SECP256R1())
        self.db = tempfile.mktemp(suffix=".db")
        self.c = self.make()
        self.key = self.c.post("/admin/create", json={"count": 1}, headers=ADMIN).get_json()["keys"][0]
        self.dev = dev("A")
        r = self.c.post("/activate", json={"key": self.key, "device": self.dev, "nonce": "n" * 16,
                                           "app": "ir.virapay.app"}).get_json()
        self.lic = r["token"]

    def hdr(self, d=None, lic=None):
        return {"X-Device": d or self.dev, "X-License": self.lic if lic is None else lic}

    def test_latest_ok_and_download_streams_verified_apk(self):
        r = self.c.get("/update/latest", headers=self.hdr())
        self.assertEqual(r.status_code, 200)
        j = r.get_json()
        self.assertEqual(j["version"], "1.9.8")
        self.assertEqual(j["size"], len(APK))
        self.assertEqual(j["sha256"], hashlib.sha256(APK).hexdigest())
        self.assertTrue(j["url"].startswith("/update/download?t="))
        d = self.c.get(j["url"])
        self.assertEqual(d.status_code, 200)
        self.assertEqual(d.data, APK)
        self.assertEqual(d.headers["Content-Length"], str(len(APK)))

    def test_license_required(self):
        self.assertEqual(self.c.get("/update/latest", headers=self.hdr(lic="")).status_code, 403)
        self.assertEqual(self.c.get("/update/latest", headers=self.hdr(lic="x.y")).status_code, 403)
        # token of device A used by device B
        self.assertEqual(self.c.get("/update/latest", headers=self.hdr(d=dev("B"))).status_code, 403)
        self.assertEqual(self.c.get("/update/latest", headers={"X-Device": "bad"}).status_code, 400)

    def test_revoked_license_refused(self):
        self.c.post("/admin/revoke", json={"key": self.key}, headers=ADMIN)
        self.assertEqual(self.c.get("/update/latest", headers=self.hdr()).status_code, 403)

    def test_license_signed_by_other_key_refused(self):
        other = server.create_app(tempfile.mktemp(), ec.generate_private_key(ec.SECP256R1()), "adm",
                                  github=FakeGitHub()).test_client()
        k = other.post("/admin/create", json={"count": 1}, headers=ADMIN).get_json()["keys"][0]
        t = other.post("/activate", json={"key": k, "device": self.dev, "nonce": "n" * 16,
                                          "app": "ir.virapay.app"}).get_json()["token"]
        self.assertEqual(self.c.get("/update/latest", headers=self.hdr(lic=t)).status_code, 403)

    def test_license_cannot_be_turned_off(self):
        c = self.make(env={"UPDATE_REQUIRE_LICENSE": "0"})
        self.assertEqual(c.get("/update/latest", headers=self.hdr(lic="")).status_code, 403)

    def test_reset_license_refused_until_reactivated(self):
        self.c.post("/admin/reset", json={"key": self.key}, headers=ADMIN)
        self.assertEqual(self.c.get("/update/latest", headers=self.hdr()).status_code, 403)

    def test_spoofed_forwarded_for_does_not_bypass_ip_limit(self):
        c = self.make(env={"UPDATE_RATE_PER_MIN": "2"})
        codes = [c.get("/update/latest", headers={**self.hdr(), "X-Forwarded-For": f"10.0.0.{i}"}).status_code
                 for i in range(3)]
        self.assertEqual(codes[-1], 429)

    def test_real_ip_from_local_proxy_is_used(self):
        c = self.make(env={"UPDATE_RATE_PER_MIN": "1"})
        a = c.get("/update/latest", headers={**self.hdr(), "X-Real-IP": "203.0.113.1"}).status_code
        b = c.get("/update/latest", headers={**self.hdr(), "X-Real-IP": "203.0.113.2"}).status_code
        self.assertEqual((a, b), (200, 200))
        # from a non-local address the header is ignored
        r = c.get("/update/latest", headers={**self.hdr(), "X-Real-IP": "203.0.113.3"},
                  environ_base={"REMOTE_ADDR": "198.51.100.9"})
        r2 = c.get("/update/latest", headers={**self.hdr(), "X-Real-IP": "203.0.113.4"},
                   environ_base={"REMOTE_ADDR": "198.51.100.9"})
        self.assertEqual((r.status_code, r2.status_code), (200, 429))

    def test_download_rate_limited_per_device(self):
        c = self.make(env={"UPDATE_RATE_PER_LICENSE_HOUR": "2"})
        url = c.get("/update/latest", headers=self.hdr()).get_json()["url"]
        codes = [c.get(url).status_code for _ in range(3)]
        self.assertEqual(codes, [200, 200, 429])

    def test_response_never_contains_github_details(self):
        j = self.c.get("/update/latest", headers=self.hdr()).get_json()
        self.assertEqual(set(j), {"ok", "version", "body", "name", "size", "sha256", "expires", "url"})
        self.assertNotIn("github", j["url"])

    def test_link_tamper_and_expiry(self):
        url = self.c.get("/update/latest", headers=self.hdr()).get_json()["url"]
        self.assertEqual(self.c.get(url[:-2] + "AA").status_code, 403)
        self.assertEqual(self.c.get("/update/download?t=").status_code, 403)
        with mock.patch("server.time.time", return_value=time.time() + 120):
            self.assertEqual(self.c.get(url).status_code, 200)
        with mock.patch("server.time.time", return_value=time.time() + 301):
            self.assertEqual(self.c.get(url).status_code, 403)

    def test_cache_10_minutes(self):
        for _ in range(3):
            self.c.get("/update/latest", headers=self.hdr())
        self.assertEqual(self.gh.latest_calls, 1)
        with mock.patch("server.time.time", return_value=time.time() + 601):
            self.c.get("/update/latest", headers=self.hdr())
        self.assertEqual(self.gh.latest_calls, 2)

    def test_rate_limit_per_license(self):
        c = self.make(env={"UPDATE_RATE_PER_LICENSE_HOUR": "2"})
        codes = [c.get("/update/latest", headers=self.hdr()).status_code for _ in range(3)]
        self.assertEqual(codes, [200, 200, 429])

    def test_rate_limit_per_ip(self):
        c = self.make(env={"UPDATE_RATE_PER_MIN": "2"})
        codes = [c.get("/update/latest", headers=self.hdr()).status_code for _ in range(3)]
        self.assertEqual(codes[-1], 429)

    def test_draft_prerelease_and_missing_asset_ignored(self):
        for rel in (release(draft=True), release(prerelease=True), release(assets=[]), release(tag_name="x")):
            c = self.make(gh=FakeGitHub(rel))
            self.assertEqual(c.get("/update/latest", headers=self.hdr()).status_code, 404)

    def test_no_token_leak_on_upstream_error(self):
        c = self.make(gh=FakeGitHub(fail=True))
        with self.assertLogs(level=logging.WARNING) as logs:
            r = c.get("/update/latest", headers=self.hdr())
        self.assertEqual(r.status_code, 502)
        self.assertNotIn(SECRET, r.get_data(as_text=True))
        self.assertNotIn(SECRET, "\n".join(logs.output))

    def test_not_configured_without_token(self):
        with mock.patch.dict(os.environ, {"VIRAPAY_UPDATE_GITHUB_TOKEN": "", "GITHUB_TOKEN": "ignored"}):
            c = server.create_app(self.db, self.priv, "adm").test_client()
        self.assertEqual(c.get("/update/latest", headers=self.hdr()).status_code, 503)


class GitHubClientTests(unittest.TestCase):
    def test_redirect_followed_without_authorization(self):
        gh = server.GitHubReleases("o/r", SECRET)
        sent = []

        class Opener:
            def open(self, req, timeout=None):
                sent.append(("api", req.full_url, dict(req.header_items())))
                raise urllib.error.HTTPError(req.full_url, 302, "Found",
                                             {"Location": "https://objects.example/apk?sig=1"}, None)

        def urlopen(req, timeout=None):
            sent.append(("cdn", req.full_url, dict(req.header_items())))
            return io.BytesIO(APK)

        with mock.patch("server.urllib.request.build_opener", return_value=Opener()), \
                mock.patch("server.urllib.request.urlopen", side_effect=urlopen):
            self.assertEqual(gh.open_asset(77).read(), APK)
        self.assertIn("Authorization", sent[0][2])
        self.assertEqual(sent[1][0], "cdn")
        self.assertNotIn("Authorization", sent[1][2])
        self.assertNotIn(SECRET, repr(sent[1]))


if __name__ == "__main__":
    unittest.main()
