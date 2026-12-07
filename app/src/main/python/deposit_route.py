"""Deposit forwarding for automatic confirmation (SPEC «VP1 + virabot API», §1, §3, §6).

Pure logic only (no Android, no network) so every rule here is unit-tested on a PC:
  * which bank SMS may leave the phone (deposit-only, never OTP / password / code SMS),
  * the advisory bank code and the destination last-4 (§1.6, §1.8),
  * the VP1 text (built by the canonical vp1.py, then re-parsed as a self check),
  * the signed `confirm_by_deposit` / `ping` bodies for virabot (§3.3),
  * mode detection (deposit vs legacy click, §6.2) and the per-code retry policy (§3.3),
  * a small persistent outbox with VP1 send caps (§6.3).
The SMS body itself is never put into any payload.
"""
import json
import os
import re
import tempfile
import threading
import time

import vp1

CATCH_UP_SECONDS = 1800          # A1: catch-up matches the SMS reader (last 25, < 30 min). 86400 dropped.
MAX_AGE_SECONDS = CATCH_UP_SECONDS  # sender-side freshness; queued rows older than this are stale
FUTURE_SKEW_SECONDS = 300        # §1.7
VP1_AFTER_HTTPS_SECONDS = 60     # deliver=both: VP1 only if https is not 2xx within 60 s (§6.3)
VP1_MIN_GAP_SECONDS = 3          # ≤ 1 VP1 SMS / 3 s
VP1_MAX_PER_HOUR = 60
VP1_MAX_PER_DAY = 300
SENT_KEYS_DAYS = 14
PING_SECONDS = 15 * 60           # §6.2: on start and every 15 min
HINT_SECONDS = 30 * 60

DELIVER_MODES = ("https", "both", "vp1")

_DIGITS = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")

# ------------------------------------------------------------------ SMS filter

# Never forwarded, whatever else the SMS says (OTP, dynamic password, card security codes).
_SENSITIVE_FA = (
    "رمز", "پویا", "یکبار مصرف", "یک بار مصرف", "یک‌بار مصرف",
    "کد تایید", "کد تأیید", "کد فعال", "کد ورود", "کد امنیتی", "کد احراز", "کد یکبار", "کد یک بار",
    "کد یک‌بار", "کد شناسایی", "کد محرمانه",
)
_SENSITIVE_EN = re.compile(r"\b(otp|cvv2?|password|passcode|pin|one[- ]time|verification|verify|login code|auth code)\b", re.I)
_MOVE_WORDS = ("واریز", "برداشت")
_STANDALONE_CODE = re.compile(r"(?<![\d,./:\-+*])\d{5,8}(?![\d,./:*])")
_PLUS_AMOUNT = re.compile(r"(?:\+[ \t]?\d[\d,]*|\d[\d,]*[ \t]?\+)")


def _norm(text):
    return (text or "").translate(_DIGITS).replace("\u066c", ",").replace("\u060c", ",")


def is_sensitive_sms(body):
    """True for OTP / password / verification-code style messages. They never leave the phone."""
    text = _norm(body)
    squashed = text.replace("\u200c", " ")
    if any(word in text or word in squashed for word in _SENSITIVE_FA):
        return True
    if _SENSITIVE_EN.search(text):
        return True
    # A 5–8 digit standalone code with no deposit/withdraw word and no "+amount" is a code SMS.
    if _STANDALONE_CODE.search(text) and not any(w in text for w in _MOVE_WORDS) and not _PLUS_AMOUNT.search(text):
        return True
    return False


def is_withdrawal(body):
    text = _norm(body)
    if "برداشت" in text and not _PLUS_AMOUNT.search(text):
        return True
    return False


def deposit_rial(body, rule, extract):
    """Deposit amount in rial, or None. `extract` is the engine's extract_deposit_rial."""
    if is_sensitive_sms(body) or is_withdrawal(body):
        return None
    rial = extract(body, rule)
    if not rial or int(rial) < 1000:
        return None
    return int(rial)


# ------------------------------------------------------------- bank and last-4

# Mirrors BankCardHelper.kt (same order, so the advisory code matches the card picture).
# Ansar, Ghavamin, Hekmat, Mehr Eghtesad and Kosar were merged into Sepah.
_BANKS = (
    ("MEL", ("mellat", "ملت"), ("610433", "991975")),
    ("MLI", ("melli", "ملی", "noor", "نور"), ("603799", "507677")),
    ("PRS", ("parsian", "پارسیان"), ("622106", "627884", "639194")),
    ("SAM", ("saman", "سامان"), ("621986",)),
    ("PAS", ("pasargad", "پاسارگاد"), ("502229", "639347")),
    ("TAV", ("توسعه تعاون", "tosee taavon", "toseetaavon"), ("502908",)),
    ("TEX", ("توسعه صادرات", "tosee saderat"), ("627648", "207177")),
    ("SAD", ("saderat", "صادرات"), ("603769",)),
    ("TEJ", ("tejarat", "تجارت"), ("627353", "585983")),
    ("KES", ("keshavarzi", "کشاورزی"), ("603770", "639217")),
    ("REF", ("refah", "رفاه"), ("589463",)),
    ("RES", ("resalat", "رسالت"), ("504172",)),
    ("AYA", ("ayandeh", "آینده"), ("636214",)),
    ("SEP", ("sepah", "سپه", "ansar", "انصار", "qavamin", "قوامین", "hekmat", "حکمت",
             "مهر اقتصاد", "mehreqtesad", "mehr eghtesad", "kosar", "کوثر"),
     ("589210", "627381", "639599", "636949", "639370", "505801")),
    ("MEH", ("مهر ایران", "mehriran", "mehr iran"), ("606373",)),
    ("ENB", ("اقتصاد نوین", "eghtesad novin", "eghtesadnovin"), ("627412",)),
    ("MSK", ("maskan", "مسکن"), ("628023",)),
    ("PST", ("postbank", "post bank", "پست بانک", "پست\u200cبانک"), ("627760",)),
    ("SAN", ("صنعت و معدن", "sanatmadan", "sanat va madan"), ("627961",)),
    ("SHA", ("shahr", "شهر"), ("502806", "504706")),
    ("DAY", ("daybank", "بانک دی"), ("502938",)),
    ("SIN", ("sina", "سینا"), ("639346",)),
    ("SAR", ("sarmayeh", "سرمایه"), ("639607",)),
    ("GAR", ("gardeshgari", "گردشگری"), ("505416", "505426")),
    ("IZA", ("ایران زمین", "iranzamin", "iran zamin"), ("505785",)),
    ("KAR", ("karafarin", "کارآفرین", "كارآفرين"), ("627488", "502910")),
    ("KHM", ("خاورمیانه", "khavarmianeh", "middle east"), ("585947",)),
    ("MOL", ("melal", "ملل"), ("606256",)),
    ("TOS", ("موسسه توسعه", "اعتباری توسعه", "tosee credit"), ("628157",)),
)


def bank_code(sender, number="", override=""):
    label = (override or "").strip()
    if label:
        low = label.lower()
        for code, names, bins in _BANKS:
            if label == names[0] or low in (n.lower() for n in names):
                return code
        named = {
            "ملت": "MEL",
            "ملی": "MLI",
            "پارسیان": "PRS",
            "سامان": "SAM",
            "پاسارگاد": "PAS",
            "صادرات": "SAD",
            "تجارت": "TEJ",
            "کشاورزی": "KES",
            "رفاه": "REF",
            "رسالت": "RES",
            "آینده": "AYA",
            "سپه": "SEP",
            "مهر ایران": "MEH",
            "اقتصاد نوین": "ENB",
            "مسکن": "MSK",
            "پست بانک": "PST",
            "توسعه تعاون": "TAV",
            "توسعه صادرات": "TEX",
            "صنعت و معدن": "SAN",
            "شهر": "SHA",
            "دی": "DAY",
            "سینا": "SIN",
            "سرمایه": "SAR",
            "گردشگری": "GAR",
            "ایران زمین": "IZA",
            "کارآفرین": "KAR",
            "خاورمیانه": "KHM",
            "ملل": "MOL",
            "توسعه": "TOS",
        }
        if label in named:
            return named[label]
    s = (sender or "").lower()
    n = re.sub(r"\D", "", _norm(number or ""))
    for code, names, bins in _BANKS:
        if any(name in s for name in names) or any(n.startswith(b) for b in bins):
            return code
    return "GEN"


def _last4(number):
    digits = re.sub(r"\D", "", _norm(number or ""))
    return digits[-4:] if len(digits) >= 4 else ""


def pick_dest_last4(sms_last4s, configured_numbers):
    """Destination last-4 (§1.6). Never the payer's.

    1. a configured card whose last-4 is printed in the SMS (exactly one such card);
    2. else the configured card when this sender has exactly one configured card;
    3. else "" (sent as "-").
    """
    mine = []
    for number in configured_numbers or []:
        l4 = _last4(number)
        if l4 and l4 not in mine:
            mine.append(l4)
    printed = [x for x in (sms_last4s or []) if x]
    hits = [l4 for l4 in mine if l4 in printed]
    if len(hits) == 1:
        return hits[0]
    if len(hits) > 1:
        return ""
    if len(mine) == 1 and len(configured_numbers or []) == 1:
        return mine[0]
    return ""


def payer_last4(sms_last4s, dest_last4, configured_numbers):
    mine = {_last4(n) for n in configured_numbers or []}
    for item in sms_last4s or []:
        if item and item != dest_last4 and item not in mine:
            return item
    return ""


def clean_tracking(value):
    text = re.sub(r"[^A-Za-z0-9]", "", _norm(value or ""))
    return text[:40]


# ------------------------------------------------------------ destination cfg

_STORE_RE = re.compile(r"^[A-Z0-9]{2,8}$")
_SECRET_RE = re.compile(r"^[A-Z2-7]{52}$")
_LINE_RE = re.compile(r"^[0-9+]{5,16}$")


def clean_destination(raw):
    """Validated destination dict from the app config, or None when VP1/API is not configured."""
    if not isinstance(raw, dict) or not raw:
        return None
    kind = raw.get("kind")
    store = (raw.get("store") or "").strip().upper()
    if kind not in ("wc", "bot") or not _STORE_RE.match(store):
        return None
    secret = (raw.get("secret") or "").strip()
    mac_len = int(raw.get("mac_len") or 8)
    deliver = raw.get("deliver") or "https"
    if deliver not in DELIVER_MODES:
        deliver = "https"
    lines = [x for x in ((raw.get("line_primary") or "").strip(), (raw.get("line_backup") or "").strip()) if _LINE_RE.match(x)]
    vp1_ok = bool(raw.get("vp1_enabled")) and bool(_SECRET_RE.match(secret)) and mac_len in (8, 10) and bool(lines)
    if not vp1_ok and deliver != "https":
        deliver = "https"
    return {
        "kind": kind,
        "store": store,
        "secret": secret if vp1_ok else "",
        "mac_len": mac_len if mac_len in (8, 10) else 8,
        "api": (raw.get("api") or "").strip(),
        "token": (raw.get("token") or "").strip(),
        "lines": lines if vp1_ok else [],
        "deliver": deliver,
        "vp1_always": bool(raw.get("vp1_always")),
        "enabled": raw.get("enabled", True) is not False,
    }


# --------------------------------------------------------------------- VP1

def build_vp1(dest, rial, ts, bank, last4, nonce=None):
    """VP1 text for this destination, or None if any field would make an invalid message."""
    if not dest or not dest.get("secret"):
        return None
    nonce = nonce or vp1.new_nonce()
    bank = bank if re.fullmatch(r"[A-Z0-9]{2,6}", bank or "") else "GEN"
    last4 = last4 if re.fullmatch(r"[0-9]{4}", last4 or "") else ""
    try:
        text = vp1.build(dest["secret"], dest["store"], int(rial), int(ts), bank, last4, nonce, dest["mac_len"])
    except Exception:
        return None
    parsed = vp1.parse(text)
    if not parsed or parsed["store"] != dest["store"] or parsed["rial"] != int(rial) or parsed["ts"] != int(ts):
        return None
    if len(text) > 160 or not re.fullmatch(r"[A-Z0-9 \-]+", text):
        return None
    return text


def build_test_ping(dest, now=None):
    """§1.8: `VP1 <store> 1000 <now> TST - <nonce> <mac>` (no deposit is created)."""
    return build_vp1(dest, 1000, int(now if now is not None else time.time()), "TST", "")


# -------------------------------------------------------------- virabot API

def api_action_url(api, action):
    base = (api or "").strip()
    if not base:
        return ""
    return base + ("&" if "?" in base else "?") + "action=" + action


def ping_body(store, app_version):
    return {"source": "virapay", "store": store, "app": app_version or ""}


def confirm_body(dest, dep, id_order=""):
    body = {
        "store": dest["store"],
        "transport": "https",
        "sms_id": str(dep["sms_id"]),
        "rial": int(dep["rial"]),
        "occurred_at": int(dep["ts"]),
        "bank": dep.get("bank") or "GEN",
        "sender": (dep.get("sender") or "")[:40],
    }
    if re.fullmatch(r"[0-9]{4}", dep.get("dest_last4") or ""):
        body["dest_last4"] = dep["dest_last4"]
    if re.fullmatch(r"[0-9]{4}", dep.get("payer_last4") or ""):
        body["payer_last4"] = dep["payer_last4"]
    tracking = clean_tracking(dep.get("tracking"))
    if tracking:
        body["tracking"] = tracking
    if id_order and re.fullmatch(r"[a-f0-9]{10}", id_order):
        body["id_order"] = id_order
    return body


def decide_mode(prev, status, body, error, store):
    """(mode, info) after a `ping`. Never switches to deposit on a failed probe (§6.2)."""
    prev = prev if prev in ("deposit", "legacy") else "legacy"
    # A rejected ping caused only by the phone clock is not a mode decision.
    # Keep the previous mode so automatic confirmation is not turned off.
    if error == "clock_skew":
        return prev, {"unknown": True, "reason": "clock_skew"}
    if error or status is None:
        return prev, {"unknown": True}
    if status == 200 and isinstance(body, dict) and body.get("ok") is True:
        if (body.get("store") or "") != store:
            return "legacy", {"reason": "store"}
        caps = body.get("capabilities") or []
        info = {
            "capabilities": [str(c) for c in caps] if isinstance(caps, list) else [],
            "last_vp1_ping": body.get("last_vp1_ping"),
            "server_time": body.get("server_time"),
            "version": body.get("version"),
        }
        if body.get("auto_confirm_active") is True and "confirm_by_deposit" in info["capabilities"]:
            return "deposit", info
        return "legacy", info
    if status in (401, 403, 404, 405) or (status and 200 <= status < 300):
        return "legacy", {"reason": "http_%s" % status}
    return prev, {"unknown": True, "reason": "http_%s" % status}


def confirm_outcome(status, body, error, tries):
    """What to do with an outbox row after a confirm_by_deposit POST (§3.3 «ViraPay behaviour»).

    Returns (action, retry_after_seconds): done | auth | legacy | retry | poison.
    """
    if error == "clock_skew":
        error = None
    if error or status is None:
        return "retry", backoff(tries)
    if 200 <= status < 300:
        return "done", 0
    if status == 401:
        return "auth", 180
    if status == 403:
        err = body.get("error") if isinstance(body, dict) else None
        if err == "disabled":
            return "legacy", 0
        return "auth", 300
    if status == 404:
        return "legacy", 0
    if status == 400:
        return ("poison", 0) if tries >= 3 else ("retry", backoff(tries))
    return "retry", backoff(tries)


def backoff(tries):
    """15 s → 30 s → … → 5 min."""
    return int(min(300, 15 * (2 ** max(0, int(tries) - 1))))


def ts_problem(ts, now):
    if not ts or int(ts) <= 0:
        return "no_time"
    if int(ts) > now + FUTURE_SKEW_SECONDS:
        return "future"
    if now - int(ts) > MAX_AGE_SECONDS:
        return "stale"
    return None


def plan(row, dest, capabilities, now):
    """Which transports to try now for one outbox row: subset of {"https", "vp1"}."""
    deliver = dest.get("deliver") or "https"
    if dest.get("kind") == "bot" and "vp1_panel" not in (capabilities or []):
        deliver = "https"  # §6.5: no bot polls the line yet (Phase B) ⇒ degrade to HTTPS
    if not dest.get("secret") or not dest.get("lines"):
        deliver = "https"
    out = []
    if deliver in ("https", "both") and row.get("https") != "done" and now >= row.get("next_https", 0):
        out.append("https")
    if deliver in ("vp1", "both") and row.get("vp1") not in ("sent",) and now >= row.get("next_vp1", 0):
        if deliver == "vp1" or dest.get("vp1_always") or now - row.get("first_at", now) >= VP1_AFTER_HTTPS_SECONDS:
            out.append("vp1")
    return out


def row_finished(row, dest=None, capabilities=None):
    """A deposit is delivered once the destination stored it (HTTPS 2xx) or the VP1 SMS left the phone."""
    return row.get("https") == "done" or row.get("vp1") == "sent"



# ------------------------------------------------------------------ atomic JSON (A1)

_write_locks = {}
_write_locks_guard = threading.Lock()


def _lock_for(path):
    key = os.path.abspath(path)
    with _write_locks_guard:
        lock = _write_locks.get(key)
        if lock is None:
            lock = threading.Lock()
            _write_locks[key] = lock
        return lock


def _fsync_dir(directory):
    try:
        fd = os.open(directory, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
    except OSError:
        return
    try:
        os.fsync(fd)
    except OSError:
        pass
    finally:
        os.close(fd)


def atomic_write_json(path, obj):
    """Write JSON so a crash leaves either the previous complete file or the new one.

    Temp file in the same directory, fsync, then os.replace. A per-path lock makes
    this the single writer for that file (Addendum A1).
    """
    path = os.path.abspath(path)
    directory = os.path.dirname(path) or "."
    os.makedirs(directory, exist_ok=True)
    tmp = None
    fd = None
    with _lock_for(path):
        try:
            fd, tmp = tempfile.mkstemp(prefix="." + os.path.basename(path) + ".", suffix=".tmp", dir=directory)
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                fd = None
                json.dump(obj, f, ensure_ascii=False)
                f.flush()
                try:
                    os.fsync(f.fileno())
                except OSError:
                    pass
            os.replace(tmp, path)
            tmp = None
            _fsync_dir(directory)
        except Exception:
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if tmp is not None:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass
            raise


# ------------------------------------------------------------------ outbox

class Outbox:
    """Deposit rows waiting for delivery, keyed by d:<store>:<rial>:<ts> (§6.3), plus VP1 caps.

    Stored as JSON in the app's private files dir (same pattern as ApprovalLedger)."""

    def __init__(self, work_dir, name="deposit_outbox.json"):
        self.path = os.path.join(work_dir, name) if work_dir else None
        self.rows = {}
        self.sent_keys = {}
        self.vp1_times = []
        self._load()

    def _load(self):
        if not self.path:
            return
        try:
            with open(self.path, encoding="utf-8") as f:
                raw = json.load(f)
            self.rows = raw.get("rows") or {}
            self.sent_keys = raw.get("sent_keys") or {}
            self.vp1_times = [float(x) for x in raw.get("vp1_times") or []]
        except Exception:
            self.rows, self.sent_keys, self.vp1_times = {}, {}, []

    def save(self):
        if not self.path:
            return
        try:
            atomic_write_json(self.path, {
                "rows": self.rows, "sent_keys": self.sent_keys, "vp1_times": self.vp1_times,
            })
        except Exception:
            pass

    def prune(self, now):
        keep = now - SENT_KEYS_DAYS * 86400
        self.sent_keys = {k: v for k, v in self.sent_keys.items() if v >= keep}
        self.rows = {k: r for k, r in self.rows.items()
                     if r.get("state") == "open" or r.get("first_at", now) >= keep}
        self.vp1_times = [t for t in self.vp1_times if t >= now - 86400]

    def add(self, dest_id, dest, dep, now):
        key = vp1.dedup_key(dest["store"], int(dep["rial"]), int(dep["ts"]))
        if key in self.rows:
            return None
        row = {
            "key": key, "dest_id": dest_id, "store": dest["store"],
            "sms_id": str(dep["sms_id"]), "rial": int(dep["rial"]), "ts": int(dep["ts"]),
            "bank": dep.get("bank") or "GEN", "sender": (dep.get("sender") or "")[:40],
            "dest_last4": dep.get("dest_last4") or "", "payer_last4": dep.get("payer_last4") or "",
            "tracking": clean_tracking(dep.get("tracking")),
            "state": "open", "first_at": now, "https": "", "https_tries": 0, "next_https": 0,
            "vp1": "", "vp1_tries": 0, "next_vp1": 0,
        }
        self.rows[key] = row
        return row

    def open_rows(self, dest_id=None):
        return [r for r in self.rows.values()
                if r.get("state") == "open" and (dest_id is None or r.get("dest_id") == dest_id)]

    def vp1_allowed(self, key, now, per_day=VP1_MAX_PER_DAY):
        """Caps: identical key never twice; ≤1 / 3 s, ≤60 / h, ≤per_day / day."""
        if key in self.sent_keys:
            return False, "sent_before"
        recent = [t for t in self.vp1_times if t > now - 86400]
        if recent and now - max(recent) < VP1_MIN_GAP_SECONDS:
            return False, "gap"
        if len([t for t in recent if t > now - 3600]) >= VP1_MAX_PER_HOUR:
            return False, "hour"
        if len(recent) >= per_day:
            return False, "day"
        return True, ""

    def note_vp1_attempt(self, now):
        self.vp1_times.append(now)

    def note_vp1_sent(self, key, now):
        self.sent_keys[key] = now

    def sent_today(self, now):
        return len([t for t in self.vp1_times if t > now - 86400])


def test_ping_text(dest_json, now=None):
    """UI «ارسال پیامک آزمایشی»: the VP1 `TST` text for a destination given as JSON (Destination.toJson)."""
    try:
        raw = json.loads(dest_json)
    except Exception:
        return ""
    raw = dict(raw, vp1_enabled=True, deliver="vp1")
    if not raw.get("line_primary"):
        raw["line_primary"] = "00000"  # the line is not part of the text; the UI checks it separately
    dest = clean_destination(raw)
    return build_test_ping(dest, now) or ""
