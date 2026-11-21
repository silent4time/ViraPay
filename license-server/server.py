"""
ViraPay license server (reference implementation).

  pip install flask cryptography
  python3 gen_keys.py                       # once
  export ADMIN_TOKEN='long-random-secret'
  python3 server.py                         # dev only, 127.0.0.1:8093; production: deploy/ (gunicorn + Apache)

Public endpoint
  POST /activate   {key, device, nonce, app}  -> {ok, token} | {ok:false, error}

Update endpoints (GitHub token stays on the server, never sent to the app)
  GET /update/latest     headers X-Device: <sha256 hex>, X-License: <signed license token>
                         -> {ok, version, body, size, sha256, url:"/update/download?t=..", expires}
  GET /update/download?t=<short-lived HMAC link>  -> streams ViraPay-<version>.apk
  A valid license is ALWAYS required (activated, not revoked, bound to the same device).
  env: VIRAPAY_UPDATE_GITHUB_TOKEN (fine-grained, read-only Contents+Metadata, server only),
       VIRAPAY_UPDATE_REPO (default silent4time/ViraPay), UPDATE_LINK_SECRET (HMAC key for links),
       UPDATE_LINK_TTL (s, 300), UPDATE_CACHE_TTL (s, 600),
       UPDATE_RATE_PER_MIN (per IP, 30), UPDATE_RATE_PER_LICENSE_HOUR (20)

Network
  Listens on HOST:PORT (default 127.0.0.1:8093); put Apache (mod_proxy) with HTTPS in front of it.
  The client IP is taken from X-Real-IP only when the request comes from the local proxy
  (127.0.0.1 / ::1); X-Forwarded-For is never trusted, so it cannot be used to dodge limits.

Admin endpoints (header  X-Admin-Token: $ADMIN_TOKEN)
  POST /admin/create  {count, note}   -> {keys:[...]}   (plain keys are shown only once)
  POST /admin/reset   {key}           -> frees the key so it can be activated on a NEW device
  POST /admin/revoke  {key}
  GET  /admin/list

Rules
  * A key is bound to the FIRST device that activates it (device = SHA-256 hash from the app).
  * Same key + same device again  -> OK (re-install / re-activation).
  * Same key + another device     -> refused ("already_used").
  * Keys are stored only as SHA-256 hashes.
  * The token is signed with ECDSA P-256; the app verifies it offline with the public key.
"""
import base64, hashlib, hmac, json, os, re, secrets, sqlite3, time
import urllib.error, urllib.request
from collections import defaultdict, deque

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from flask import Flask, Response, jsonify, request

DB_PATH = os.environ.get("LICENSE_DB", "licenses.db")
KEY_PATH = os.environ.get("LICENSE_PRIVATE_KEY", "private.pem")
APP_ID = os.environ.get("LICENSE_APP_ID", "ir.virapay.app")
RATE_LIMIT = int(os.environ.get("RATE_LIMIT_PER_MIN", "20"))
TRUSTED_PROXIES = {"127.0.0.1", "::1"}


def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def key_hash(key: str) -> str:
    return hashlib.sha256(key.strip().upper().encode()).hexdigest()


APK_RE = re.compile(r"^ViraPay-[0-9A-Za-z.\-]+\.apk$")


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


class GitHubReleases:
    """Reads releases of a (private) repo with a server-side token. The token is only ever put in
    the Authorization header of requests to api.github.com, never logged, never returned."""

    def __init__(self, repo, token, timeout=20):
        self.repo, self._token, self.timeout = repo, token, timeout

    def _api(self, url, accept):
        req = urllib.request.Request(url, headers={
            "Authorization": "Bearer " + self._token, "Accept": accept,
            "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "ViraPay-update-server"})
        return urllib.request.build_opener(_NoRedirect).open(req, timeout=self.timeout)

    def latest(self):
        with self._api(f"https://api.github.com/repos/{self.repo}/releases/latest",
                       "application/vnd.github+json") as r:
            return json.loads(r.read().decode())

    def open_asset(self, asset_id):
        """Returns a file-like stream of the asset. GitHub answers 302 to a short-lived signed URL;
        that URL is fetched WITHOUT the Authorization header (and never forwarded to clients)."""
        url = f"https://api.github.com/repos/{self.repo}/releases/assets/{int(asset_id)}"
        try:
            return self._api(url, "application/octet-stream")
        except urllib.error.HTTPError as e:
            if e.code not in (301, 302, 303, 307, 308):
                raise
            loc = e.headers.get("Location")
            if not loc or not loc.startswith("https://"):
                raise
            req = urllib.request.Request(loc, headers={"User-Agent": "ViraPay-update-server",
                                                       "Accept": "application/octet-stream"})
            return urllib.request.urlopen(req, timeout=self.timeout)


def pick_release(rel):
    """Mirrors the app rules: no draft/prerelease, tag minus leading v, asset ViraPay-*.apk."""
    if not isinstance(rel, dict) or rel.get("draft") or rel.get("prerelease"):
        return None
    version = str(rel.get("tag_name", "")).strip().lstrip("vV")
    if not re.match(r"^\d+(\.\d+)*(-[0-9A-Za-z.\-]+)?$", version):
        return None
    for a in rel.get("assets") or []:
        if APK_RE.match(a.get("name", "")):
            digest = a.get("digest") or ""
            return {"version": version, "body": rel.get("body") or "", "asset_id": int(a["id"]),
                    "name": a["name"], "size": int(a.get("size") or 0),
                    "sha256": digest[7:].lower() if digest.startswith("sha256:") else None}
    return None


def create_app(db_path=DB_PATH, private_key=None, admin_token=None, github=None, link_secret=None):
    app = Flask(__name__)
    admin_token = admin_token or os.environ.get("ADMIN_TOKEN", "")
    if private_key is None:
        with open(KEY_PATH, "rb") as f:
            private_key = serialization.load_pem_private_key(f.read(), password=None)
    hits = defaultdict(deque)

    def client_ip():
        remote = request.remote_addr or "?"
        real = request.headers.get("X-Real-IP", "").strip()
        if remote in TRUSTED_PROXIES and real:
            return real
        return remote

    def db():
        con = sqlite3.connect(db_path)
        con.row_factory = sqlite3.Row
        con.execute("""CREATE TABLE IF NOT EXISTS licenses(
            key_hash TEXT PRIMARY KEY, device TEXT, activated_at INTEGER,
            revoked INTEGER DEFAULT 0, note TEXT, created_at INTEGER)""")
        return con

    def limited():
        q, now = hits[client_ip()], time.time()
        while q and now - q[0] > 60:
            q.popleft()
        if len(q) >= RATE_LIMIT:
            return True
        q.append(now)
        return False

    def admin_only():
        sent = request.headers.get("X-Admin-Token", "")
        return bool(admin_token) and hmac.compare_digest(sent, admin_token)

    def sign(payload: dict) -> str:
        raw = json.dumps(payload, separators=(",", ":"), sort_keys=True).encode()
        sig = private_key.sign(raw, ec.ECDSA(hashes.SHA256()))  # DER, same format Java expects
        return b64u(raw) + "." + b64u(sig)

    @app.post("/activate")
    def activate():
        if limited():
            return jsonify(ok=False, error="rate_limited"), 429
        d = request.get_json(silent=True) or {}
        key, device, nonce = (d.get("key") or ""), (d.get("device") or ""), (d.get("nonce") or "")
        if not key or len(device) != 64 or len(nonce) < 16 or d.get("app") != APP_ID:
            return jsonify(ok=False, error="bad_request"), 400
        con = db()
        row = con.execute("SELECT * FROM licenses WHERE key_hash=?", (key_hash(key),)).fetchone()
        if row is None:
            return jsonify(ok=False, error="invalid_key"), 404
        if row["revoked"]:
            return jsonify(ok=False, error="revoked"), 403
        if row["device"] is None:
            con.execute("UPDATE licenses SET device=?, activated_at=? WHERE key_hash=? AND device IS NULL",
                        (device, int(time.time()), row["key_hash"]))
            con.commit()
            row = con.execute("SELECT * FROM licenses WHERE key_hash=?", (row["key_hash"],)).fetchone()
        if not hmac.compare_digest(row["device"], device):
            return jsonify(ok=False, error="already_used"), 409
        token = sign({"key": row["key_hash"][:16], "dev": device, "nonce": nonce,
                      "iat": int(time.time()), "v": 1})
        return jsonify(ok=True, token=token)

    @app.post("/admin/create")
    def create():
        if not admin_only():
            return jsonify(ok=False, error="forbidden"), 403
        d = request.get_json(silent=True) or {}
        count = max(1, min(int(d.get("count", 1)), 500))
        con, keys = db(), []
        for _ in range(count):
            k = "-".join(secrets.token_hex(2).upper() for _ in range(4))
            con.execute("INSERT INTO licenses(key_hash,note,created_at) VALUES(?,?,?)",
                        (key_hash(k), d.get("note", ""), int(time.time())))
            keys.append(k)
        con.commit()
        return jsonify(ok=True, keys=keys)

    @app.post("/admin/reset")
    def reset():
        if not admin_only():
            return jsonify(ok=False, error="forbidden"), 403
        key = (request.get_json(silent=True) or {}).get("key", "")
        con = db()
        n = con.execute("UPDATE licenses SET device=NULL, activated_at=NULL WHERE key_hash=?",
                        (key_hash(key),)).rowcount
        con.commit()
        return jsonify(ok=n == 1)

    @app.post("/admin/revoke")
    def revoke():
        if not admin_only():
            return jsonify(ok=False, error="forbidden"), 403
        key = (request.get_json(silent=True) or {}).get("key", "")
        con = db()
        n = con.execute("UPDATE licenses SET revoked=1 WHERE key_hash=?", (key_hash(key),)).rowcount
        con.commit()
        return jsonify(ok=n == 1)

    @app.get("/admin/list")
    def list_all():
        if not admin_only():
            return jsonify(ok=False, error="forbidden"), 403
        rows = db().execute("SELECT key_hash,device,activated_at,revoked,note FROM licenses").fetchall()
        return jsonify(ok=True, licenses=[{**dict(r), "key_hash": r["key_hash"][:12]} for r in rows])

    # ------------------------------------------------------------------ updates
    if github is None:
        gh_token = os.environ.get("VIRAPAY_UPDATE_GITHUB_TOKEN", "").strip()
        repo = os.environ.get("VIRAPAY_UPDATE_REPO", "silent4time/ViraPay")
        github = GitHubReleases(repo, gh_token) if gh_token else None
    link_secret = (link_secret or os.environ.get("UPDATE_LINK_SECRET", "").encode()
                   or secrets.token_bytes(32))
    link_ttl = int(os.environ.get("UPDATE_LINK_TTL", "300"))
    cache_ttl = int(os.environ.get("UPDATE_CACHE_TTL", "600"))
    ip_rate = int(os.environ.get("UPDATE_RATE_PER_MIN", "30"))
    lic_rate = int(os.environ.get("UPDATE_RATE_PER_LICENSE_HOUR", "20"))
    upd_hits, lic_hits, dl_hits = defaultdict(deque), defaultdict(deque), defaultdict(deque)
    cache = {"at": 0.0, "rel": None}
    public_key = private_key.public_key()

    def over(bucket, ident, limit, window):
        q, now = bucket[ident], time.time()
        while q and now - q[0] > window:
            q.popleft()
        if len(q) >= limit:
            return True
        q.append(now)
        return False

    def b64u_dec(x):
        return base64.urlsafe_b64decode(x + "=" * (-len(x) % 4))

    def check_license(device, token):
        """Same checks the app does (signature, device) plus server state (not revoked, same device)."""
        try:
            p, sgn = token.split(".")
            raw = b64u_dec(p)
            public_key.verify(b64u_dec(sgn), raw, ec.ECDSA(hashes.SHA256()))
            payload = json.loads(raw)
        except Exception:
            return None
        if not hmac.compare_digest(str(payload.get("dev", "")), device):
            return None
        prefix = str(payload.get("key", ""))
        if not re.fullmatch(r"[0-9a-f]{16}", prefix):
            return None
        row = db().execute("SELECT device, revoked FROM licenses WHERE key_hash LIKE ?",
                           (prefix + "%",)).fetchone()
        if row is None or row["revoked"] or row["device"] != device:
            return None
        return prefix

    def latest_release():
        now = time.time()
        if cache["rel"] is not None and now - cache["at"] < cache_ttl:
            return cache["rel"]
        rel = pick_release(github.latest())
        cache.update(at=now, rel=rel)
        return rel

    def make_link(asset_id, device):
        exp = int(time.time()) + link_ttl
        msg = f"{asset_id}.{exp}.{device}"
        mac = hmac.new(link_secret, msg.encode(), hashlib.sha256).digest()
        return b64u(msg.encode()) + "." + b64u(mac), exp

    def read_link(t):
        try:
            p, m = t.split(".")
            msg = b64u_dec(p)
            if not hmac.compare_digest(hmac.new(link_secret, msg, hashlib.sha256).digest(), b64u_dec(m)):
                return None
            asset_id, exp, device = msg.decode().split(".")
            if int(exp) < time.time():
                return None
            return int(asset_id), device
        except Exception:
            return None

    @app.get("/update/latest")
    def update_latest():
        if over(upd_hits, client_ip(), ip_rate, 60):
            return jsonify(ok=False, error="rate_limited"), 429
        device = request.headers.get("X-Device", "")
        if not re.fullmatch(r"[0-9a-f]{64}", device):
            return jsonify(ok=False, error="bad_request"), 400
        lic = check_license(device, request.headers.get("X-License", ""))
        if lic is None:
            return jsonify(ok=False, error="license_required"), 403
        if over(lic_hits, lic, lic_rate, 3600):
            return jsonify(ok=False, error="rate_limited"), 429
        if github is None:
            return jsonify(ok=False, error="not_configured"), 503
        try:
            rel = latest_release()
        except Exception as e:  # never echo upstream details (could contain URLs)
            app.logger.warning("GitHub latest failed: %s", type(e).__name__)
            return jsonify(ok=False, error="upstream"), 502
        if rel is None:
            return jsonify(ok=False, error="no_release"), 404
        t, exp = make_link(rel["asset_id"], device)
        return jsonify(ok=True, version=rel["version"], body=rel["body"], name=rel["name"],
                       size=rel["size"], sha256=rel["sha256"], expires=exp,
                       url="/update/download?t=" + t)

    @app.get("/update/download")
    def update_download():
        if over(upd_hits, client_ip(), ip_rate, 60):
            return jsonify(ok=False, error="rate_limited"), 429
        link = read_link(request.args.get("t", ""))
        if link is None:
            return jsonify(ok=False, error="link_expired"), 403
        asset_id, device = link
        if over(dl_hits, device, lic_rate, 3600):
            return jsonify(ok=False, error="rate_limited"), 429
        if github is None:
            return jsonify(ok=False, error="not_configured"), 503
        rel = cache["rel"]
        try:
            if rel is None or rel["asset_id"] != asset_id:
                rel = latest_release()
            if rel is None or rel["asset_id"] != asset_id:
                return jsonify(ok=False, error="link_expired"), 403
            up = github.open_asset(asset_id)
        except Exception as e:
            app.logger.warning("GitHub asset failed: %s", type(e).__name__)
            return jsonify(ok=False, error="upstream"), 502

        def gen():
            with up:
                while True:
                    chunk = up.read(64 * 1024)
                    if not chunk:
                        break
                    yield chunk

        headers = {"Content-Disposition": f'attachment; filename="{rel["name"]}"',
                   "Cache-Control": "no-store"}
        if rel["size"]:
            headers["Content-Length"] = str(rel["size"])
        return Response(gen(), mimetype="application/vnd.android.package-archive", headers=headers)

    return app


if __name__ == "__main__":
    # Development only; production runs gunicorn (see deploy/virapay-server.service).
    create_app().run(host=os.environ.get("HOST", "127.0.0.1"), port=int(os.environ.get("PORT", "8093")))
