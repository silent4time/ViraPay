"""VP1 reference implementation for ViraPay (Chaquopy, Python >= 3.8, stdlib only).
Canonical copy: SPEC.md appendix A. Output must be byte-identical to vp1.php."""
import base64
import hashlib
import hmac
import re
import secrets as _secrets

LABEL = b"viracard-sms-v1"


def b32(raw: bytes) -> str:
    return base64.b32encode(raw).decode("ascii").rstrip("=")


def new_secret() -> str:
    return b32(_secrets.token_bytes(32))


def new_nonce() -> str:
    return b32(_secrets.token_bytes(3))[:4]  # 20 bits


def key(sms_secret: str) -> bytes:
    return hmac.new(sms_secret.encode("ascii"), LABEL, hashlib.sha256).digest()


def canonical(store, rial, ts, bank, last4, nonce) -> str:
    return "VP1|%s|%d|%d|%s|%s|%s" % (store, rial, ts, bank, last4, nonce)


def mac(sms_secret, store, rial, ts, bank, last4, nonce, length=8) -> str:
    raw = hmac.new(key(sms_secret), canonical(store, rial, ts, bank, last4, nonce).encode("ascii"), hashlib.sha256).digest()
    return b32(raw)[:length]


def build(sms_secret, store, rial, ts, bank, last4, nonce, length=8) -> str:
    m = mac(sms_secret, store, rial, ts, bank, last4, nonce, length)
    return "VP1 %s %d %d %s %s %s %s" % (store, rial, ts, bank, last4 or "-", nonce, m)


def dedup_key(store, rial, ts) -> str:
    return "d:%s:%d:%d" % (store, rial, ts)


_RE = re.compile(r"^VP1 ([A-Z0-9]{2,8}) ([1-9][0-9]{3,12}) ([1-9][0-9]{9}) ([A-Z0-9]{2,6}) ([0-9]{4}|-) ([A-Z2-7]{4}) ([A-Z2-7]{8,12})$")
_FA = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")


def normalize(text: str) -> str:
    text = text.translate(_FA)
    text = re.sub("[\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]", "", text)
    return re.sub(r"\s+", " ", text).strip().upper()


def parse(sms: str):
    m = _RE.match(normalize(sms))
    if not m:
        return None
    return {"store": m[1], "rial": int(m[2]), "ts": int(m[3]), "bank": m[4],
            "last4": "" if m[5] == "-" else m[5], "nonce": m[6], "mac": m[7]}
