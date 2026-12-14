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
import base64, hashlib, hmac, io, json, os, re, secrets, sqlite3, tempfile, time, urllib.parse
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
PRO_APK_RE = re.compile(r"^ViraPayPro-[0-9A-Za-z.\-]+\.apk$")

# Prices in rial. Keep identical to app LicenseCatalog. Each month is 30 days,
# counted from the payment SMS time, not from the buyer's clock.
# An open order lives 30 minutes. Two open orders may share an amount: the Pro
# app then asks the manager bot, and only that confirmation settles one of them.
LICENSE_PLANS = ((1, 5_000_000), (3, 12_000_000), (6, 20_000_000), (12, 35_000_000))
LICENSE_MONTH_SECONDS = 30 * 86400
LICENSE_ORDER_TTL = 30 * 60
# Chat. User and reply files are 5 MiB. A broadcast file may be 50 MiB because it is
# streamed to disk beside the database, not held in SQLite or in a JSON body.
# deploy/ raises gunicorn and Apache timeouts to 600s so that upload can finish.
# PHP is not on this path. 50 MiB in 600s needs about 0.7 Mbit/s.
SUPPORT_TEXT_MAX = 4000
SUPPORT_USER_FILE_MAX = 5 * 1024 * 1024
SUPPORT_BROADCAST_FILE_MAX = 50 * 1024 * 1024
SUPPORT_PER_HOUR = 40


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

    def recent(self):
        """Newest releases. Drafts are included when the token can see them; only the Pro
        channel is allowed to pick one, and only a draft tagged pro-v…."""
        with self._api(f"https://api.github.com/repos/{self.repo}/releases?per_page=20",
                       "application/vnd.github+json") as r:
            data = json.loads(r.read().decode())
        return data if isinstance(data, list) else []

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


def version_key(version):
    """Release (no dash) sorts above a pre-release of the same numbers."""
    core, _, pre = version.partition("-")
    nums = tuple(int(x) if x.isdigit() else 0 for x in core.split("."))
    return (nums, 0 if pre else 1, pre)


def pick_release(rel, allow_prerelease=False, pro=False):
    """Customers never see a draft or a Pro file. Pro updates come only from an unpublished
    draft whose tag is pro-v… and whose file is ViraPayPro-*.apk."""
    if not isinstance(rel, dict):
        return None
    raw_tag = str(rel.get("tag_name", "")).strip()
    if pro:
        if not rel.get("draft") or not raw_tag.lower().startswith("pro-"):
            return None
        raw_tag = raw_tag[4:]
    else:
        if rel.get("draft"):
            return None
        if rel.get("prerelease") and not allow_prerelease:
            return None
    version = raw_tag.lstrip("vV")
    if not re.match(r"^\d+(\.\d+)*(-[0-9A-Za-z.\-]+)?$", version):
        return None
    pattern = PRO_APK_RE if pro else APK_RE
    for a in rel.get("assets") or []:
        if pattern.match(a.get("name", "")):
            digest = a.get("digest") or ""
            return {"version": version, "body": rel.get("body") or "", "asset_id": int(a["id"]),
                    "name": a["name"], "size": int(a.get("size") or 0),
                    "sha256": digest[7:].lower() if digest.startswith("sha256:") else None,
                    "prerelease": bool(rel.get("prerelease"))}
    return None


def pick_best(releases, allow_prerelease=False, pro=False):
    found = []
    for rel in releases or []:
        picked = pick_release(rel, allow_prerelease=allow_prerelease, pro=pro)
        if picked:
            found.append(picked)
    if not found:
        return None
    return max(found, key=lambda r: version_key(r["version"]))


def create_app(db_path=DB_PATH, private_key=None, admin_token=None, github=None, link_secret=None, shop_token=None):
    app = Flask(__name__)
    # Backstop. before_request below is stricter on every path except broadcast.
    app.config["MAX_CONTENT_LENGTH"] = SUPPORT_BROADCAST_FILE_MAX + 2 * 1024 * 1024
    admin_token = admin_token or os.environ.get("ADMIN_TOKEN", "")
    shop_token = (shop_token if shop_token is not None else os.environ.get("LICENSE_SHOP_TOKEN", "")).strip()
    if private_key is None:
        with open(KEY_PATH, "rb") as f:
            private_key = serialization.load_pem_private_key(f.read(), password=None)
    hits = defaultdict(deque)

    @app.before_request
    def cap_body():
        length = request.content_length
        if not length or length < 0:
            return None
        path = request.path or ""
        if path == "/support/broadcast":
            cap = SUPPORT_BROADCAST_FILE_MAX + 1024 * 1024
        elif path in ("/support/message", "/support/reply"):
            cap = SUPPORT_USER_FILE_MAX + 2 * 1024 * 1024
        else:
            cap = 256 * 1024
        if length > cap:
            return jsonify(ok=False, error="too_large"), 413
        return None

    @app.errorhandler(413)
    def too_large(_err):
        return jsonify(ok=False, error="too_large"), 413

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
        con.execute("""CREATE TABLE IF NOT EXISTS license_orders(
            id TEXT PRIMARY KEY, device TEXT NOT NULL, months INTEGER NOT NULL,
            rial INTEGER NOT NULL, base_exp INTEGER, state TEXT NOT NULL,
            sms_id TEXT, token TEXT, exp INTEGER, created_at INTEGER NOT NULL)""")
        con.execute("""CREATE TABLE IF NOT EXISTS license_desk(
            id INTEGER PRIMARY KEY CHECK (id = 1), card TEXT NOT NULL, holder TEXT)""")
        con.execute("""CREATE TABLE IF NOT EXISTS license_sms(
            sms_id TEXT PRIMARY KEY, body TEXT NOT NULL)""")
        con.execute("""CREATE TABLE IF NOT EXISTS license_prices(
            months INTEGER PRIMARY KEY, rial INTEGER NOT NULL)""")
        con.execute("""CREATE TABLE IF NOT EXISTS support_messages(
            id INTEGER PRIMARY KEY AUTOINCREMENT, ticket TEXT UNIQUE, device TEXT NOT NULL,
            body TEXT NOT NULL, logs TEXT, license_note TEXT, filename TEXT, mime TEXT,
            file BLOB, created_at INTEGER NOT NULL, delivered INTEGER DEFAULT 0)""")
        con.execute("""CREATE TABLE IF NOT EXISTS support_replies(
            id INTEGER PRIMARY KEY AUTOINCREMENT, ticket TEXT NOT NULL,
            body TEXT NOT NULL, created_at INTEGER NOT NULL)""")
        con.execute("""CREATE TABLE IF NOT EXISTS support_seen(
            device TEXT NOT NULL, reply_id INTEGER NOT NULL,
            PRIMARY KEY (device, reply_id))""")
        for table, name, ddl in (
            ("support_messages", "file_rel", "TEXT"),
            ("support_messages", "size", "INTEGER DEFAULT 0"),
            ("support_messages", "read_admin", "INTEGER DEFAULT 0"),
            ("support_replies", "device", "TEXT"),
            ("support_replies", "filename", "TEXT"),
            ("support_replies", "mime", "TEXT"),
            ("support_replies", "file", "BLOB"),
            ("support_replies", "file_rel", "TEXT"),
            ("support_replies", "size", "INTEGER DEFAULT 0"),
        ):
            have = {row[1] for row in con.execute("PRAGMA table_info(%s)" % table)}
            if name not in have:
                con.execute("ALTER TABLE %s ADD COLUMN %s %s" % (table, name, ddl))
        con.execute("CREATE INDEX IF NOT EXISTS idx_support_msg_device ON support_messages(device, id)")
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
    beta_cache = {"at": 0.0, "rel": None}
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
        if int(payload.get("v") or 0) == 2:
            if int(payload.get("exp") or 0) <= time.time():
                return None
            return "off"
        prefix = str(payload.get("key", ""))
        if not re.fullmatch(r"[0-9a-f]{16}", prefix):
            return None
        row = db().execute("SELECT device, revoked FROM licenses WHERE key_hash LIKE ?",
                           (prefix + "%",)).fetchone()
        if row is None or row["revoked"] or row["device"] != device:
            return None
        return prefix

    def latest_release(beta=False):
        slot = beta_cache if beta else cache
        now = time.time()
        if slot["rel"] is not None and now - slot["at"] < cache_ttl:
            return slot["rel"]
        if beta and hasattr(github, "recent"):
            rel = pick_best(github.recent(), allow_prerelease=True, pro=True)
        else:
            rel = pick_release(github.latest())
        slot.update(at=now, rel=rel)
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
        auth = request.headers.get("Authorization", "")
        bearer = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
        beta = (request.headers.get("X-Update-Channel", "") == "beta"
                and bool(shop_token) and hmac.compare_digest(bearer, shop_token))
        if beta:
            lic = "pro"
        else:
            lic = check_license(device, request.headers.get("X-License", ""))
            if lic is None:
                return jsonify(ok=False, error="license_required"), 403
        if over(lic_hits, lic, lic_rate, 3600):
            return jsonify(ok=False, error="rate_limited"), 429
        if github is None:
            return jsonify(ok=False, error="not_configured"), 503
        try:
            rel = latest_release(beta=beta)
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
        rel = cache["rel"] if cache["rel"] and cache["rel"]["asset_id"] == asset_id else None
        if rel is None and beta_cache["rel"] and beta_cache["rel"]["asset_id"] == asset_id:
            rel = beta_cache["rel"]
        try:
            if rel is None:
                rel = latest_release(False)
            if (rel is None or rel["asset_id"] != asset_id) and hasattr(github, "recent"):
                rel = latest_release(True)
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

    def shop_bearer_ok():
        if not shop_token:
            return False
        auth = request.headers.get("Authorization", "")
        given = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
        return bool(given) and hmac.compare_digest(given, shop_token)

    def read_signed():
        raw = request.get_data() or b""
        ts = request.headers.get("X-ViraPay-Timestamp", "")
        eid = request.headers.get("X-ViraPay-Id", "")
        sig = (request.headers.get("X-ViraPay-Signature") or "").strip()
        if not shop_token or not re.fullmatch(r"\d+", ts) or not re.fullmatch(r"[0-9a-f]{32}", eid):
            return None
        if abs(time.time() - int(ts)) > 300:
            return None
        mac = "sha256=" + hmac.new(shop_token.encode(), f"{ts}.{eid}.".encode() + raw, hashlib.sha256).hexdigest()
        if not hmac.compare_digest(mac, sig):
            return None
        try:
            body = json.loads(raw.decode())
        except Exception:
            return None
        return body if isinstance(body, dict) else None

    def offline_exp(token, device):
        """Verified v2 expiry, or None. Does not require the token to still be in date."""
        try:
            p, sgn = token.split(".")
            raw = b64u_dec(p)
            public_key.verify(b64u_dec(sgn), raw, ec.ECDSA(hashes.SHA256()))
            payload = json.loads(raw)
        except Exception:
            return None
        if int(payload.get("v") or 0) != 2:
            return None
        if not hmac.compare_digest(str(payload.get("dev", "")), device):
            return None
        exp = int(payload.get("exp") or 0)
        return exp if exp > 0 else None

    def sign_offline(device, exp):
        raw = ('{"dev":"%s","exp":%d,"v":2}' % (device, int(exp))).encode()
        sig = private_key.sign(raw, ec.ECDSA(hashes.SHA256()))
        return b64u(raw) + "." + b64u(sig)

    def plan_rial(months, con=None):
        own = con is None
        if own:
            con = db()
        row = con.execute("SELECT rial FROM license_prices WHERE months=?", (int(months),)).fetchone()
        if row is not None and int(row["rial"]) > 0:
            return int(row["rial"])
        for m, rial in LICENSE_PLANS:
            if m == months:
                return rial
        return None

    def plan_list(con):
        out = []
        for months, default in LICENSE_PLANS:
            rial = plan_rial(months, con)
            out.append({"months": months, "rial": rial, "toman": rial // 10})
        return out

    def promote_stale(con, now=None):
        """Past the auto-match window the order stays open, for the manager. It is not cancelled."""
        now = int(now or time.time())
        con.execute(
            "UPDATE license_orders SET state='review' WHERE state='pending' AND created_at<=?",
            (now - LICENSE_ORDER_TTL,))

    def mask_support(text):
        """Card numbers and bank-SMS lines never stay in a support message."""
        raw = str(text or "")
        raw = re.sub(r"(?:\d[\s\-]*){16,}", "••••", raw)
        kept = []
        for line in raw.splitlines():
            digits = sum(ch.isdigit() for ch in line)
            if digits >= 8 and any(word in line for word in ("واریز", "برداشت", "مانده", "موجودی")):
                continue
            kept.append(line)
        return "\n".join(kept)[:4000]

    @app.post("/license/desk")
    def license_desk():
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        d = request.get_json(silent=True) or {}
        card = re.sub(r"\D", "", str(d.get("number") or ""))
        if len(card) != 16:
            return jsonify(ok=False, error="bad_card"), 400
        holder = str(d.get("holder") or "")[:80]
        con = db()
        con.execute("INSERT OR REPLACE INTO license_desk(id, card, holder) VALUES(1, ?, ?)", (card, holder))
        con.commit()
        return jsonify(ok=True)

    @app.post("/license/order")
    def license_order():
        if limited():
            return jsonify(ok=False, error="rate_limited"), 429
        d = request.get_json(silent=True) or {}
        device = str(d.get("device") or "")
        months = int(d.get("months") or 0)
        rial = plan_rial(months)
        if not re.fullmatch(r"[0-9a-f]{64}", device) or rial is None:
            return jsonify(ok=False, error="bad_request"), 400
        con = db()
        desk = con.execute("SELECT card, holder FROM license_desk WHERE id=1").fetchone()
        if desk is None:
            return jsonify(ok=False, error="card_missing"), 409
        now = int(time.time())
        promote_stale(con, now)
        fresh = con.execute(
            "SELECT * FROM license_orders WHERE device=? AND state='pending' ORDER BY created_at DESC",
            (device,)).fetchone()
        if fresh is not None and int(fresh["months"]) == months and int(fresh["rial"]) == rial:
            con.commit()
            return jsonify(ok=True, order_id=fresh["id"], rial=rial, toman=rial // 10,
                           card=desk["card"], holder=desk["holder"] or "", months=months)
        if fresh is not None:
            con.execute("UPDATE license_orders SET state='review' WHERE id=? AND state='pending'", (fresh["id"],))
        base = offline_exp(str(d.get("token") or ""), device)
        order_id = secrets.token_hex(8)
        con.execute(
            "INSERT INTO license_orders(id, device, months, rial, base_exp, state, created_at) VALUES(?,?,?,?,?,'pending',?)",
            (order_id, device, months, rial, base, now))
        con.commit()
        return jsonify(ok=True, order_id=order_id, rial=rial, toman=rial // 10,
                       card=desk["card"], holder=desk["holder"] or "", months=months)

    @app.get("/license/order")
    def license_order_status():
        device = request.args.get("device", "")
        order_id = request.args.get("id", "")
        if not re.fullmatch(r"[0-9a-f]{64}", device) or not re.fullmatch(r"[0-9a-f]{16}", order_id):
            return jsonify(ok=False, error="bad_request"), 400
        con = db()
        row = con.execute("SELECT * FROM license_orders WHERE id=? AND device=?", (order_id, device)).fetchone()
        if row is None:
            return jsonify(ok=False, error="not_found"), 404
        state = row["state"]
        if state == "pending" and int(time.time()) - int(row["created_at"]) > LICENSE_ORDER_TTL:
            con.execute("UPDATE license_orders SET state='review' WHERE id=? AND state='pending'", (order_id,))
            con.commit()
            state = "review"
        out = {"ok": True, "state": state}
        if state == "confirmed" and row["token"]:
            out["token"] = row["token"]
            out["exp"] = row["exp"]
        return jsonify(out)

    def match_orders(rial, occurred):
        con = db()
        now = int(time.time())
        rows = con.execute(
            "SELECT * FROM license_orders WHERE state='pending' AND rial=? AND created_at<=? AND created_at>?",
            (int(rial), int(occurred), now - LICENSE_ORDER_TTL)).fetchall()
        return rows

    def confirm_order(con, row, sms_id, occurred):
        """Sign the offline license. The buyer checks it on the phone after that; nothing else is asked."""
        start = occurred
        if row["base_exp"] and int(row["base_exp"]) > occurred:
            start = int(row["base_exp"])
        exp = start + int(row["months"]) * LICENSE_MONTH_SECONDS
        token = sign_offline(row["device"], exp)
        cur = con.execute(
            "UPDATE license_orders SET state='confirmed', sms_id=?, token=?, exp=? WHERE id=? AND state IN ('pending','review')",
            (sms_id, token, exp, row["id"]))
        return token, exp, cur.rowcount

    def finish_payment(body):
        sms_id = str(body.get("sms_id") or "")
        if not sms_id:
            return jsonify(ok=True, result="review")
        con = db()
        seen = con.execute("SELECT body FROM license_sms WHERE sms_id=?", (sms_id,)).fetchone()
        if seen is not None:
            return Response(seen["body"], mimetype="application/json")
        try:
            rial = int(body.get("rial"))
        except (TypeError, ValueError):
            return jsonify(ok=True, result="review")
        occurred = int(body.get("occurred_at") or time.time())
        if occurred > int(time.time()) + 120:
            occurred = int(time.time())
        rows = match_orders(rial, occurred)
        rows = sorted(rows, key=lambda r: (int(r["created_at"]), r["id"]))
        if len(rows) == 0:
            result = {"ok": True, "result": "no_invoice"}
        elif len(rows) > 1:
            # Same amount, more than one buyer. Leave them for the manager. Do not auto-sign.
            ids = [r["id"] for r in rows]
            con.execute(
                "UPDATE license_orders SET state='review' WHERE id IN (%s) AND state='pending'" % ",".join("?" * len(ids)),
                ids)
            result = {"ok": True, "result": "review", "orders": [
                {"id": r["id"], "months": int(r["months"]), "device": r["device"][:8],
                 "created_at": int(r["created_at"]), "rial": int(r["rial"])}
                for r in rows
            ]}
        else:
            row = rows[0]
            token, exp, n = confirm_order(con, row, sms_id, occurred)
            if n != 1:
                result = {"ok": True, "result": "review"}
            else:
                result = {"ok": True, "result": "confirmed", "order_id": row["id"],
                          "device": row["device"], "months": int(row["months"]), "token": token}
        raw = json.dumps(result, separators=(",", ":"), ensure_ascii=False)
        con.execute("INSERT OR REPLACE INTO license_sms(sms_id, body) VALUES(?, ?)", (sms_id, raw))
        con.commit()
        return Response(raw, mimetype="application/json")

    @app.post("/license/settle")
    def license_settle():
        """Pro asks for this after the manager taps confirm on the backup bot. One SMS settles one order."""
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        d = request.get_json(silent=True) or {}
        order_id = str(d.get("order_id") or "")
        sms_id = str(d.get("sms_id") or "")
        if not re.fullmatch(r"[0-9a-f]{16}", order_id) or not sms_id or len(sms_id) > 80:
            return jsonify(ok=False, error="bad_request"), 400
        try:
            occurred = int(d.get("occurred_at") or 0)
        except (TypeError, ValueError):
            return jsonify(ok=False, error="bad_request"), 400
        if occurred <= 0:
            return jsonify(ok=False, error="bad_request"), 400
        if occurred > int(time.time()) + 120:
            occurred = int(time.time())
        con = db()
        row = con.execute("SELECT * FROM license_orders WHERE id=?", (order_id,)).fetchone()
        if row is None:
            return jsonify(ok=False, error="not_found"), 404
        if row["state"] == "confirmed" and row["sms_id"] == sms_id:
            return jsonify(ok=True, result="confirmed", order_id=order_id,
                           device=row["device"], months=int(row["months"]), token=row["token"] or "")
        taken = con.execute(
            "SELECT id FROM license_orders WHERE sms_id=? AND state='confirmed'", (sms_id,)).fetchone()
        if taken is not None:
            return jsonify(ok=False, error="sms_used"), 409
        if row["state"] not in ("pending", "review"):
            return jsonify(ok=False, error="closed"), 409
        if int(row["created_at"]) > occurred:
            occurred = int(row["created_at"])
        token, exp, n = confirm_order(con, row, sms_id, occurred)
        if n != 1:
            return jsonify(ok=False, error="expired"), 409
        con.commit()
        return jsonify(ok=True, result="confirmed", order_id=order_id, exp=exp,
                       device=row["device"], months=int(row["months"]), token=token)

    @app.post("/license/hook")
    def license_hook():
        if not shop_token:
            return jsonify(ok=False, error="not_configured"), 503
        body = read_signed()
        if body is None:
            return jsonify(ok=False, error="unauthorized"), 401
        event = str(body.get("event") or "")
        if event == "ping":
            return jsonify(ok=True, features=["inquiry"])
        if event == "payment":
            return finish_payment(body)
        return jsonify(ok=True, result="review")

    @app.post("/license/inquiry")
    def license_inquiry():
        if not shop_token:
            return jsonify(ok=False, error="not_configured"), 503
        body = read_signed()
        if body is None:
            return jsonify(ok=False, error="unauthorized"), 401
        try:
            rial = int(body.get("rial"))
        except (TypeError, ValueError):
            return jsonify(ok=True, match="ambiguous")
        occurred = int(body.get("occurred_at") or time.time())
        n = len(match_orders(rial, occurred))
        match = "yes" if n == 1 else "no" if n == 0 else "ambiguous"
        return jsonify(ok=True, match=match)

    @app.get("/license/plans")
    def license_plans():
        return jsonify(ok=True, plans=plan_list(db()))

    @app.post("/license/prices")
    def license_prices():
        """Pro sets the four prices. The buyer reads them from /license/plans."""
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        d = request.get_json(silent=True) or {}
        rows = d.get("plans")
        if not isinstance(rows, list) or not rows:
            return jsonify(ok=False, error="bad_request"), 400
        known = {m for m, _ in LICENSE_PLANS}
        clean = []
        for row in rows:
            if not isinstance(row, dict):
                return jsonify(ok=False, error="bad_request"), 400
            try:
                months = int(row.get("months"))
                rial = int(row.get("rial"))
            except (TypeError, ValueError):
                return jsonify(ok=False, error="bad_request"), 400
            if months not in known or rial <= 0 or rial > 10 ** 13:
                return jsonify(ok=False, error="bad_request"), 400
            clean.append((months, rial))
        con = db()
        for months, rial in clean:
            con.execute("INSERT OR REPLACE INTO license_prices(months, rial) VALUES(?, ?)", (months, rial))
        con.commit()
        return jsonify(ok=True, plans=plan_list(con))

    @app.get("/license/queue")
    def license_queue():
        """Orders the manager still has to accept or reject. Pro polls this."""
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        con = db()
        promote_stale(con)
        con.commit()
        rows = con.execute(
            "SELECT id, device, months, rial, created_at FROM license_orders WHERE state='review' ORDER BY created_at"
        ).fetchall()
        return jsonify(ok=True, orders=[
            {"id": r["id"], "months": int(r["months"]), "device": r["device"][:8],
             "rial": int(r["rial"]), "created_at": int(r["created_at"])}
            for r in rows
        ])

    @app.post("/license/reject")
    def license_reject():
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        d = request.get_json(silent=True) or {}
        order_id = str(d.get("order_id") or "")
        if not re.fullmatch(r"[0-9a-f]{16}", order_id):
            return jsonify(ok=False, error="bad_request"), 400
        con = db()
        row = con.execute("SELECT state FROM license_orders WHERE id=?", (order_id,)).fetchone()
        if row is None:
            return jsonify(ok=False, error="not_found"), 404
        if row["state"] == "rejected":
            return jsonify(ok=True, result="rejected")
        if row["state"] not in ("pending", "review"):
            return jsonify(ok=False, error="closed"), 409
        con.execute(
            "UPDATE license_orders SET state='rejected' WHERE id=? AND state IN ('pending','review')",
            (order_id,))
        con.commit()
        return jsonify(ok=True, result="rejected")

    # ------------------------------------------------------------------ support chat
    def files_dir():
        parent = os.path.dirname(os.path.abspath(db_path)) or "."
        base = os.path.splitext(os.path.basename(db_path))[0]
        folder = os.path.join(parent, base + "-support-files")
        os.makedirs(folder, exist_ok=True)
        return folder

    def safe_filename(raw):
        name = re.sub(r"[^0-9A-Za-z.\-_ \u0600-\u06FF]", "", str(raw or ""))[:80].strip(" .")
        return name or "file"

    def same_text(a, b):
        a, b = str(a or ""), str(b or "")
        if not a or len(a) != len(b):
            return False
        return hmac.compare_digest(a, b)

    def discard_file(tmp):
        if tmp and os.path.exists(tmp):
            try:
                os.remove(tmp)
            except OSError:
                pass

    def spool_file(stream, limit):
        folder = files_dir()
        fd, tmp = tempfile.mkstemp(prefix="up-", dir=folder)
        size = 0
        try:
            with os.fdopen(fd, "wb") as out:
                while True:
                    chunk = stream.read(64 * 1024)
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > limit:
                        raise OverflowError("file_too_big")
                    out.write(chunk)
        except Exception:
            discard_file(tmp)
            raise
        if size <= 0:
            discard_file(tmp)
            return None, 0
        return tmp, size

    def keep_file(tmp, rel):
        if not re.fullmatch(r"[mr]-[0-9]+", rel):
            discard_file(tmp)
            raise ValueError("bad_rel")
        os.replace(tmp, os.path.join(files_dir(), rel))
        return rel

    def stored_path(rel):
        if not rel or not re.fullmatch(r"[mr]-[0-9]+", str(rel)):
            return None
        path = os.path.join(files_dir(), str(rel))
        return path if os.path.isfile(path) else None

    def form_values():
        ctype = (request.content_type or "").lower()
        if "multipart/form-data" in ctype:
            return request.form
        return request.get_json(silent=True) or {}

    def take_upload(limit, allow_b64):
        """None when there is no file. A string is an error code. Else (name, mime, tmp, size)."""
        ctype = (request.content_type or "").lower()
        if "multipart/form-data" in ctype:
            upload = request.files.get("file")
            if upload is None:
                return None
            try:
                tmp, size = spool_file(upload.stream, limit)
            except OverflowError:
                return "file_too_big"
            if tmp is None:
                return None
            name = safe_filename(request.form.get("filename") or upload.filename)
            mime = str(request.form.get("mime") or upload.mimetype or "application/octet-stream")[:60]
            return name, mime, tmp, size
        if not allow_b64:
            return None
        raw = (request.get_json(silent=True) or {}).get("file_b64")
        if not raw:
            return None
        try:
            blob = base64.b64decode(str(raw), validate=False)
        except Exception:
            return "bad_file"
        if len(blob) > limit:
            return "file_too_big"
        if len(blob) == 0:
            return None
        tmp, size = spool_file(io.BytesIO(blob), limit)
        if tmp is None:
            return None
        data = request.get_json(silent=True) or {}
        return safe_filename(data.get("filename")), str(data.get("mime") or "application/octet-stream")[:60], tmp, size

    def has_stored(row):
        return bool(row["file_rel"]) or row["file"] is not None

    def line_from_message(row):
        return {
            "id": "m%d" % int(row["id"]),
            "kind": "user",
            "text": row["body"] or "",
            "filename": row["filename"] or "",
            "has_file": has_stored(row),
            "created_at": int(row["created_at"]),
            "unread": int(row["read_admin"] or 0) == 0,
        }

    def line_from_reply(row, seen_ids):
        kind = "broadcast" if row["ticket"] == "*" else "reply"
        return {
            "id": "r%d" % int(row["id"]),
            "kind": kind,
            "text": row["body"] or "",
            "filename": row["filename"] or "",
            "has_file": has_stored(row),
            "created_at": int(row["created_at"]),
            "unread": int(row["id"]) not in seen_ids,
        }

    def user_lines(con, device, include_broadcast):
        rows = con.execute(
            "SELECT id, body, filename, created_at, read_admin, file, file_rel "
            "FROM support_messages WHERE device=? ORDER BY id",
            (device,),
        ).fetchall()
        replies = con.execute(
            "SELECT id, ticket, device, body, filename, created_at, file, file_rel FROM support_replies "
            "WHERE ticket!='*' AND (device=? OR ticket IN "
            "(SELECT ticket FROM support_messages WHERE device=? AND ticket!='')) ORDER BY id",
            (device, device),
        ).fetchall()
        if include_broadcast:
            replies = list(replies) + list(con.execute(
                "SELECT id, ticket, device, body, filename, created_at, file, file_rel "
                "FROM support_replies WHERE ticket='*' ORDER BY id"
            ).fetchall())
        seen_ids = {int(s["reply_id"]) for s in con.execute(
            "SELECT reply_id FROM support_seen WHERE device=?", (device,))}
        lines = [line_from_message(r) for r in rows]
        used = set()
        for row in replies:
            if int(row["id"]) in used:
                continue
            used.add(int(row["id"]))
            lines.append(line_from_reply(row, seen_ids))
        lines.sort(key=lambda item: (item["created_at"], item["id"]))
        return lines

    def conversation_rows(con):
        devices = con.execute(
            "SELECT device, SUM(CASE WHEN COALESCE(read_admin,0)=0 THEN 1 ELSE 0 END) AS unread, "
            "MAX(created_at) AS at FROM support_messages GROUP BY device"
        ).fetchall()
        out = []
        for row in devices:
            device = row["device"]
            last = con.execute(
                "SELECT body, filename, created_at FROM support_messages WHERE device=? ORDER BY id DESC LIMIT 1",
                (device,),
            ).fetchone()
            reply = con.execute(
                "SELECT body, filename, created_at FROM support_replies WHERE device=? AND ticket!='*' "
                "ORDER BY id DESC LIMIT 1",
                (device,),
            ).fetchone()
            preview, filename, at = "", "", int(row["at"] or 0)
            if last is not None:
                preview, filename, at = last["body"] or "", last["filename"] or "", int(last["created_at"])
            if reply is not None and int(reply["created_at"]) >= at:
                preview, filename, at = reply["body"] or "", reply["filename"] or "", int(reply["created_at"])
            out.append({
                "device": device,
                "label": device[:8],
                "preview": (preview or "")[:180],
                "filename": filename or "",
                "created_at": at,
                "unread": int(row["unread"] or 0),
            })
        out.sort(key=lambda item: item["created_at"], reverse=True)
        return out

    def send_stored(row):
        name = (row["filename"] or "file").replace('"', "").replace("\r", "").replace("\n", "")
        ascii_name = name.encode("ascii", "ignore").decode().strip() or "file"
        quoted = urllib.parse.quote(name, safe="")
        mime = row["mime"] or "application/octet-stream"
        headers = {
            "Content-Disposition": "attachment; filename=\"%s\"; filename*=UTF-8''%s" % (ascii_name, quoted),
            "Cache-Control": "no-store",
            "X-Content-Type-Options": "nosniff",
        }
        path = stored_path(row["file_rel"])
        if path:
            size = os.path.getsize(path)
            headers["Content-Length"] = str(size)

            def gen():
                with open(path, "rb") as handle:
                    while True:
                        chunk = handle.read(64 * 1024)
                        if not chunk:
                            break
                        yield chunk

            return Response(gen(), mimetype=mime, headers=headers)
        if row["file"] is None:
            return jsonify(ok=False, error="not_found"), 404
        return Response(row["file"], mimetype=mime, headers=headers)

    def device_header():
        return str(request.headers.get("X-Device") or "")

    def valid_device(value):
        return re.fullmatch(r"[0-9a-f]{64}", str(value or "")) is not None

    @app.post("/support/message")
    def support_message():
        upload = take_upload(SUPPORT_USER_FILE_MAX, allow_b64=True)
        if isinstance(upload, str):
            return jsonify(ok=False, error=upload), 400
        d = form_values()
        device = str(d.get("device") or "")
        if not valid_device(device):
            if isinstance(upload, tuple):
                discard_file(upload[2])
            return jsonify(ok=False, error="bad_request"), 400
        text = mask_support(str(d.get("text") or "").strip())
        if not text and upload is None:
            return jsonify(ok=False, error="bad_request"), 400
        if len(text) > SUPPORT_TEXT_MAX:
            text = text[:SUPPORT_TEXT_MAX]
        logs = mask_support(d.get("logs") or "")
        note = mask_support(str(d.get("license_note") or ""))[:300]
        filename, mime, tmp, size = ("", "", None, 0)
        if isinstance(upload, tuple):
            filename, mime, tmp, size = upload
        now = int(time.time())
        con = db()
        hour = con.execute(
            "SELECT COUNT(*) AS n FROM support_messages WHERE device=? AND created_at>?",
            (device, now - 3600)).fetchone()["n"]
        if int(hour) >= SUPPORT_PER_HOUR:
            discard_file(tmp)
            return jsonify(ok=False, error="limited"), 429
        try:
            cur = con.execute(
                "INSERT INTO support_messages(ticket, device, body, logs, license_note, filename, mime, "
                "file, file_rel, size, created_at, delivered, read_admin) "
                "VALUES('', ?, ?, ?, ?, ?, ?, NULL, NULL, ?, ?, 0, 0)",
                (device, text, logs, note, filename, mime, int(size), now))
            mid = int(cur.lastrowid)
            ticket = "VP-%d" % (1000 + mid)
            rel = None
            if tmp:
                rel = keep_file(tmp, "m-%d" % mid)
                tmp = None
            con.execute("UPDATE support_messages SET ticket=?, file_rel=? WHERE id=?", (ticket, rel, mid))
            con.commit()
        except Exception:
            discard_file(tmp)
            raise
        return jsonify(ok=True, ticket=ticket, id="m%d" % mid)

    @app.get("/support/inbox")
    def support_inbox():
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        con = db()
        rows = con.execute(
            "SELECT id, ticket, device, body, logs, license_note, filename, created_at, delivered, "
            "file, file_rel, read_admin FROM support_messages ORDER BY id DESC LIMIT 200"
        ).fetchall()
        replies = con.execute(
            "SELECT ticket, body, created_at FROM support_replies ORDER BY id DESC LIMIT 200"
        ).fetchall()
        return jsonify(ok=True, messages=[
            {"id": int(r["id"]), "ticket": r["ticket"], "device": r["device"][:8],
             "text": r["body"], "logs": r["logs"] or "", "license_note": r["license_note"] or "",
             "filename": r["filename"] or "", "has_file": has_stored(r),
             "created_at": int(r["created_at"]), "delivered": int(r["delivered"] or 0),
             "unread": int(r["read_admin"] or 0) == 0}
            for r in rows
        ], replies=[
            {"ticket": r["ticket"], "text": r["body"], "created_at": int(r["created_at"])}
            for r in replies
        ], conversations=conversation_rows(con))

    @app.get("/support/thread")
    def support_thread():
        con = db()
        if shop_bearer_ok() and request.args.get("scope") == "broadcast":
            rows = con.execute(
                "SELECT id, ticket, device, body, filename, created_at, file, file_rel "
                "FROM support_replies WHERE ticket='*' ORDER BY id"
            ).fetchall()
            return jsonify(ok=True, messages=[line_from_reply(r, set()) for r in rows])
        if shop_bearer_ok() and request.args.get("device"):
            device = str(request.args.get("device") or "")
            if not valid_device(device):
                return jsonify(ok=False, error="bad_request"), 400
            return jsonify(ok=True, messages=user_lines(con, device, False))
        device = device_header()
        if not valid_device(device):
            return jsonify(ok=False, error="bad_request"), 400
        return jsonify(ok=True, messages=user_lines(con, device, True))

    @app.get("/support/unread")
    def support_unread():
        if shop_bearer_ok() and request.headers.get("X-ViraPay-Role") == "admin":
            conv = conversation_rows(db())
            pending = [c for c in conv if c["unread"]]
            latest = pending[0]["preview"] if pending else ""
            return jsonify(ok=True, unread=sum(c["unread"] for c in conv), latest=latest[:180], conversations=conv)
        device = device_header()
        if not valid_device(device):
            return jsonify(ok=False, error="bad_request"), 400
        pending = [ln for ln in user_lines(db(), device, True) if ln["kind"] != "user" and ln["unread"]]
        latest = pending[-1]["text"] if pending else ""
        return jsonify(ok=True, unread=len(pending), latest=(latest or "")[:180])

    @app.post("/support/reply")
    def support_reply():
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        upload = take_upload(SUPPORT_USER_FILE_MAX, allow_b64=True)
        if isinstance(upload, str):
            return jsonify(ok=False, error=upload), 400
        d = form_values()
        ticket = str(d.get("ticket") or "")
        device = str(d.get("device") or "")
        text = mask_support(str(d.get("text") or "").strip())
        if upload is None and (not text or len(text) > SUPPORT_TEXT_MAX):
            return jsonify(ok=False, error="bad_request"), 400
        text = text[:SUPPORT_TEXT_MAX]
        con = db()
        if re.fullmatch(r"VP-\d+", ticket):
            row = con.execute("SELECT id, device FROM support_messages WHERE ticket=?", (ticket,)).fetchone()
            if row is None:
                if isinstance(upload, tuple):
                    discard_file(upload[2])
                return jsonify(ok=False, error="not_found"), 404
            device = row["device"]
        elif not valid_device(device):
            if isinstance(upload, tuple):
                discard_file(upload[2])
            return jsonify(ok=False, error="bad_request"), 400
        filename, mime, tmp, size = ("", "", None, 0)
        if isinstance(upload, tuple):
            filename, mime, tmp, size = upload
        if not text and not filename:
            discard_file(tmp)
            return jsonify(ok=False, error="bad_request"), 400
        try:
            cur = con.execute(
                "INSERT INTO support_replies(ticket, body, created_at, device, filename, mime, file_rel, size) "
                "VALUES(?, ?, ?, ?, ?, ?, NULL, ?)",
                (ticket or "", text, int(time.time()), device, filename, mime, int(size)))
            rid = int(cur.lastrowid)
            rel = None
            if tmp:
                rel = keep_file(tmp, "r-%d" % rid)
                tmp = None
                con.execute("UPDATE support_replies SET file_rel=? WHERE id=?", (rel, rid))
            con.commit()
        except Exception:
            discard_file(tmp)
            raise
        return jsonify(ok=True, id="r%d" % rid)

    @app.post("/support/broadcast")
    def support_broadcast():
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        upload = take_upload(SUPPORT_BROADCAST_FILE_MAX, allow_b64=False)
        if isinstance(upload, str):
            return jsonify(ok=False, error=upload), 400
        d = form_values()
        text = mask_support(str(d.get("text") or "").strip())[:SUPPORT_TEXT_MAX]
        filename, mime, tmp, size = ("", "", None, 0)
        if isinstance(upload, tuple):
            filename, mime, tmp, size = upload
        if not text and not filename:
            discard_file(tmp)
            return jsonify(ok=False, error="bad_request"), 400
        con = db()
        try:
            cur = con.execute(
                "INSERT INTO support_replies(ticket, body, created_at, device, filename, mime, file_rel, size) "
                "VALUES('*', ?, ?, '*', ?, ?, NULL, ?)",
                (text, int(time.time()), filename, mime, int(size)))
            rid = int(cur.lastrowid)
            rel = None
            if tmp:
                rel = keep_file(tmp, "r-%d" % rid)
                tmp = None
                con.execute("UPDATE support_replies SET file_rel=? WHERE id=?", (rel, rid))
            con.commit()
        except Exception:
            discard_file(tmp)
            raise
        return jsonify(ok=True, id="r%d" % rid)

    @app.post("/support/ack")
    def support_ack():
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        d = request.get_json(silent=True) or {}
        ids = d.get("ids") if isinstance(d.get("ids"), list) else []
        con = db()
        for raw in ids[:200]:
            text = str(raw)
            if text.startswith("m"):
                text = text[1:]
            try:
                mid = int(text)
            except (TypeError, ValueError):
                continue
            con.execute("UPDATE support_messages SET delivered=1, read_admin=1 WHERE id=?", (mid,))
        con.commit()
        return jsonify(ok=True)

    @app.post("/support/seen")
    def support_seen():
        device = device_header()
        if not valid_device(device):
            return jsonify(ok=False, error="bad_request"), 400
        d = request.get_json(silent=True) or {}
        ids = d.get("ids") if isinstance(d.get("ids"), list) else []
        con = db()
        for raw in ids[:200]:
            text = str(raw)
            if not text.startswith("r"):
                continue
            try:
                rid = int(text[1:])
            except ValueError:
                continue
            row = con.execute("SELECT ticket, device FROM support_replies WHERE id=?", (rid,)).fetchone()
            if row is None:
                continue
            allowed = row["ticket"] == "*" or same_text(row["device"], device)
            if not allowed and row["ticket"]:
                allowed = con.execute(
                    "SELECT 1 FROM support_messages WHERE device=? AND ticket=?",
                    (device, row["ticket"])).fetchone() is not None
            if not allowed:
                continue
            con.execute("INSERT OR IGNORE INTO support_seen(device, reply_id) VALUES(?, ?)", (device, rid))
        con.commit()
        return jsonify(ok=True)

    @app.get("/support/file/<kind>/<int:fid>")
    def support_file_v2(kind, fid):
        if kind not in ("m", "r"):
            return jsonify(ok=False, error="not_found"), 404
        admin = shop_bearer_ok()
        device = device_header()
        if not admin and not valid_device(device):
            return jsonify(ok=False, error="forbidden"), 403
        con = db()
        if kind == "m":
            row = con.execute(
                "SELECT device, filename, mime, file, file_rel FROM support_messages WHERE id=?", (fid,)
            ).fetchone()
            if row is None or not has_stored(row):
                return jsonify(ok=False, error="not_found"), 404
            if not admin and not same_text(row["device"], device):
                return jsonify(ok=False, error="not_found"), 404
            return send_stored(row)
        row = con.execute(
            "SELECT ticket, device, filename, mime, file, file_rel FROM support_replies WHERE id=?", (fid,)
        ).fetchone()
        if row is None or not has_stored(row):
            return jsonify(ok=False, error="not_found"), 404
        if not admin:
            allowed = row["ticket"] == "*" or same_text(row["device"], device)
            if not allowed and row["ticket"]:
                allowed = con.execute(
                    "SELECT 1 FROM support_messages WHERE device=? AND ticket=?",
                    (device, row["ticket"])).fetchone() is not None
            if not allowed:
                return jsonify(ok=False, error="not_found"), 404
        return send_stored(row)

    @app.get("/support/file/<int:mid>")
    def support_file(mid):
        if not shop_bearer_ok():
            return jsonify(ok=False, error="forbidden"), 403
        row = db().execute(
            "SELECT filename, mime, file, file_rel FROM support_messages WHERE id=?", (mid,)).fetchone()
        if row is None or not has_stored(row):
            return jsonify(ok=False, error="not_found"), 404
        return send_stored(row)

    return app


if __name__ == "__main__":
    # Development only; production runs gunicorn (see deploy/virapay-server.service).
    create_app().run(host=os.environ.get("HOST", "127.0.0.1"), port=int(os.environ.get("PORT", "8093")))
