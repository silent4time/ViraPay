import hashlib
import hmac
import os
import re
import json
import time
import uuid
import asyncio
import urllib.error
import urllib.parse
import urllib.request
from telethon import TelegramClient, events
from telethon.errors import SessionPasswordNeededError
import receipt_ocr

import deposit_route as dr

# Official Telegram public client credentials (Desktop) used as defaults
# so users do not need to register an app on my.telegram.org.
DEFAULT_API_ID = 2040
DEFAULT_API_HASH = "b18441a1ff607e10a989891a5462e627"

_phone_code_hash = None
_used_sms_ids = set()
_gw_loop = None
_gw_client = None
_bale_user = None
_stop_requested = False
_wake_event = None
_wake_seq = 0

# Official Bale bot API (Telegram-compatible). tapi.bale.ai is the current host
# from https://docs.bale.ai ; the others are fallbacks if that host is unreachable.
BALE_API_BASES = (
    "https://tapi.bale.ai/bot",
    "https://api.bale.ai/bot",
    "https://tap33.me/bot",
)

_ORDER_WORDS = ["درخواست خرید", "سفارش جدید", "ثبت سفارش", "فاکتور خرید"]
_CONFIRM_WORDS = [
    "آیا سند واریزی فوق مورد تایید است",
    "آیا سند واریزی مورد تایید است",
    "سند واریزی فوق مورد تایید است",
    "مورد تایید است",
    "تایید واریز",
    "تایید فیش",
]
_APPROVE_BUTTON_WORDS = ["تایید", "تأیید", "قبول", "مورد تایید", "ارسال سفارش"]

SMS_MAX_AGE_MS = int(dr.CATCH_UP_SECONDS * 1000)  # A1: 1800 s, same as deposit_route
_USED_FILE = "used_sms.json"
LINK_CHECK_SECONDS = 180  # reconnect Telegram, Bale and site APIs on this cadence
VITRIN_SMS_SECONDS = 15  # bank SMS must not wait for the 3-minute link check

# Persian / Arabic-Indic digits -> ASCII, so "+۵٬۰۰۰" is read as "+5,000"
_DIGIT_MAP = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")

_DEPOSIT_WORDS = ["واریز", "ایداع", "deposit", "variz"]
_WITHDRAW_WORDS = ["برداشت", "withdraw", "bardasht", "انتقال از", "خرید"]


def _normalize(text):
    # U+066C (Arabic thousands separator) is a comma. U+060C (Arabic comma) is punctuation,
    # so it must not glue itself to the following amount.
    return (text or "").translate(_DIGIT_MAP).replace("٬", ",").replace("،", " ")


def sender_matches(hint, sender):
    """Phone numbers compare on the last 10 digits. Any other sender stays a substring match."""
    hint = _normalize(hint or "").strip()
    who = _normalize(sender or "").strip()
    if not hint:
        return False
    hint_body = re.sub(r"[\s+\-()]", "", hint)
    hint_digits = re.sub(r"\D", "", hint)
    who_digits = re.sub(r"\D", "", who)
    if hint_body.isdigit() and len(hint_digits) >= 10 and len(who_digits) >= 10:
        return hint_digits[-10:] == who_digits[-10:]
    return hint.lower() in who.lower()


def _resolve_credentials(api_id, api_hash):
    """Fallback to built-in official Telegram credentials if not provided."""
    try:
        aid = int(api_id) if api_id else DEFAULT_API_ID
        if aid <= 0:
            aid = DEFAULT_API_ID
    except Exception:
        aid = DEFAULT_API_ID

    ahash = str(api_hash).strip() if api_hash else DEFAULT_API_HASH
    if not ahash:
        ahash = DEFAULT_API_HASH

    return aid, ahash


# ---------------------------------------------------------------- used SMS ids

def _load_used(work_dir):
    """Already-consumed SMS ids survive a service restart (prevents re-using one deposit twice)."""
    global _used_sms_ids
    try:
        with open(os.path.join(work_dir, _USED_FILE), encoding="utf-8") as f:
            _used_sms_ids = set(str(x) for x in json.load(f))
    except Exception:
        _used_sms_ids = set()


def _save_used(work_dir):
    try:
        ids = sorted(_used_sms_ids, key=lambda v: int(v) if v.isdigit() else 0)[-500:]
        dr.atomic_write_json(os.path.join(work_dir, _USED_FILE), ids)
    except Exception:
        pass


# ------------------------------------------------------------ SMS format rules

# Date / time / balance / account tokens must never be read as a deposit amount.
# Optional space between a sign and a number is only a space or tab: never a newline
# (the Mehr Iran bug was `500,000+\n1405` matching as +1405 because `\s` includes `\n`).
_DATE_RE = re.compile(
    r"(?<!\d)\d{2,4}[/\-.]\d{1,2}[/\-.]\d{1,2}"
    r"(?:[ \t]*-[ \t]*\d{1,2}:\d{2}(?::\d{2})?)?(?!\d)"
)
_TIME_RE = re.compile(r"(?<!\d)\d{1,2}:\d{2}(?::\d{2})?(?!\d)")
_BALANCE_RE = re.compile(r"(?:مانده|موجودی)[ \t]*[:：]?[ \t]*[+\-−–]?[ \t]*\d[\d,]*")
_MASKED_ID_RE = re.compile(r"(?<![\d,])\d{2,}[xX*ـ_]{2,}[\dxX*ـ_]*\d{2,}(?!\d)")
_CARD16_RE = re.compile(r"(?<!\d)(?:\d{4}[\s\-]*){3}\d{4}(?!\d)")
_LONG_DIGITS_RE = re.compile(r"(?<!\d)\d{13,}(?!\d)")
# Masked card / account digits printed by banks: `4047…2001`, `4047..2001`, `4047xx2001`,
# `4047xxxxxxxxxx2001`, `6037****1234`. The two 4-digit chunks are never an amount.
_MASK_CH = "*xXـ_•●·×"
_CARD_MASK_RE = re.compile(
    r"(?<![\d.,/:])(\d{4,6})[ \t\-]*"
    r"(?:\.{2,}|[…⋯]+"
    r"|[*ـ_•●·×](?:[ \t\-]*[" + _MASK_CH + r"])*"
    r"|[xX]{2,}(?:[ \t\-]*[" + _MASK_CH + r"])*)"
    r"[ \t\-]*(\d{4})(?!\d)"
)
_AMOUNT_NUM = r"(?:\d{1,3}(?:,\d{3})+|\d{1,12})"
_SIGNED_AMOUNT_RE = re.compile(
    r"(?<![\d./:])"
    r"(?P<lsign>[+\-−–])?[ \t]?"
    r"(?P<num>" + _AMOUNT_NUM + r")"
    r"[ \t]?(?P<tsign>[+\-−–])?"
    r"(?![\d,./:])"
)


def _blank_non_amounts(text):
    """Replace dates, times, balances and account/card numbers with spaces (length-preserving)."""
    for pat in (_CARD_MASK_RE, _DATE_RE, _TIME_RE, _BALANCE_RE, _MASKED_ID_RE, _CARD16_RE, _LONG_DIGITS_RE):
        text = pat.sub(lambda m: " " * len(m.group(0)), text)
    return text


def _sign_kind(ch):
    if not ch:
        return ""
    if ch == "+":
        return "+"
    if ch in "-−–":
        return "-"
    return ""


def _iter_amounts(text):
    """Yield (rial, sign) for number tokens that are not dates/balances/accounts.

    `sign` is '+' or '-' when a leading or trailing sign sits on the same line as
    the number, otherwise ''.
    """
    cleaned = _blank_non_amounts(_normalize(text or ""))
    for match in _SIGNED_AMOUNT_RE.finditer(cleaned):
        raw = match.group("num").replace(",", "")
        if not raw.isdigit():
            continue
        value = int(raw)
        if value <= 0:
            continue
        left = _sign_kind(match.group("lsign"))
        right = _sign_kind(match.group("tsign"))
        if left and right and left != right:
            continue
        yield value, (left or right)


def build_rule(sample):
    """
    Learn how this bank writes a DEPOSIT from a sample SMS:
      - "plus": the amount is written with a leading or trailing + (e.g. +5,000,000 or 500,000+)
      - "word": otherwise, a deposit keyword (واریز, deposit...) found in the sample
    The returned dict shape {plus, word} is unchanged so rules already stored on phones still apply.
    """
    s = _normalize(sample)
    if any(sign == "+" for _value, sign in _iter_amounts(s)):
        return {"plus": True, "word": None}
    low = s.lower()
    for w in _DEPOSIT_WORDS:
        if w in low:
            return {"plus": False, "word": w}
    return {"plus": False, "word": None}


def amount_matches(body, rial, rule=None):
    """True only for a DEPOSIT of exactly `rial` rials ("+5,000" must not match "+5,000,000")."""
    got = extract_deposit_rial(body, rule)
    return got is not None and int(got) == int(rial)


def match_bank_sms(activity, expected_rial, sender_hint, rule=None):
    """Like check_bank_sms, but does not consume the SMS. Returns (ok, body, sms_id)."""
    sms_list = json.loads(activity.getSmsInboxJson())
    now_ms = int(time.time() * 1000)

    for sms in sms_list:
        sms_id = str(sms.get("id", ""))
        sender = sms.get("sender", "")
        body = sms.get("body", "")
        date_ms = sms.get("date", 0)

        if sms_id in _used_sms_ids:
            continue
        if date_ms and now_ms - date_ms > SMS_MAX_AGE_MS:
            continue

        # sender AND amount must both match
        if sender_hint and sender_matches(sender_hint, sender) and not dr.is_sensitive_sms(body) and amount_matches(body, expected_rial, rule):
            return True, body, sms_id

    return False, None, None


def consume_sms(work_dir, sms_id):
    if not sms_id:
        return
    _used_sms_ids.add(str(sms_id))
    if work_dir:
        _save_used(work_dir)


def check_bank_sms(activity, expected_rial, sender_hint, rule=None, work_dir=None):
    ok, body, sms_id = match_bank_sms(activity, expected_rial, sender_hint, rule)
    if ok:
        consume_sms(work_dir, sms_id)
    return ok, body


# ------------------------------------------------------- receipt text helpers

def is_order_text(text):
    t = text or ""
    return any(w in t for w in _ORDER_WORDS) and ("تومان" in t or "ریال" in t)


def is_confirm_text(text):
    t = text or ""
    return any(w in t for w in _CONFIRM_WORDS)


DEFAULT_TRIGGERS = (
    "یک پرداخت جدید انجام شده است",
    "خرید سرویس جدید",
)
DEFAULT_APPROVE_LABEL = "تایید پرداخت"
PHOTO_WINDOW_SEC = 120


def parse_paid_rial(text):
    """Rials from «مبلغ پرداختی» only. Ignores balance and the price inside the product name."""
    norm = _normalize(text)
    match = re.search(r"مبلغ\s*پرداختی\s*[:：]?\s*([\d,]+)\s*تومان", norm)
    if not match:
        return None
    toman = int(match.group(1).replace(",", ""))
    if toman <= 0:
        return None
    return toman * 10


def active_triggers(keywords):
    cleaned = [str(item).strip() for item in (keywords or []) if str(item).strip()]
    return cleaned or list(DEFAULT_TRIGGERS)


def is_payment_notice(text, keywords=None):
    body = text or ""
    if any(phrase in body for phrase in active_triggers(keywords)):
        return True
    return parse_paid_rial(body) is not None and extract_tracking_code(body) is not None


_DONE_MARKERS = ("تاییدشده", "تأییدشده", "تاییدشد", "تأییدشد", "پرداختشد", "انجامشد")


def _button_text(label):
    raw = _normalize(label or "")
    for mark in ("✅", "❌", "⭕", "✔️", "✔", "☑", "🟢"):
        raw = raw.replace(mark, " ")
    return " ".join(raw.split())


def label_already_confirmed(label):
    """True when the button says the receipt was already approved."""
    compact = "".join(_button_text(label).split())
    return any(marker in compact for marker in _DONE_MARKERS)


def button_is_approve(label, approve_label=None):
    """True only for the configured approve button, never رد / بلاک / a random first button."""
    raw = _button_text(label)
    if any(bad in raw for bad in ("رد پرداخت", "بلاک")):
        return False
    if label_already_confirmed(raw):
        return False
    want = _button_text(approve_label or DEFAULT_APPROVE_LABEL) or DEFAULT_APPROVE_LABEL
    return want in raw


def approve_button_pending(labels, approve_label=None):
    """False when the approve button is gone or the notice was already confirmed.

    None means the buttons could not be read, so the notice is not skipped.
    """
    if labels is None:
        return True
    if any(label_already_confirmed(label) for label in labels):
        return False
    if not labels:
        return False
    return any(button_is_approve(label, approve_label) for label in labels)


def message_button_labels(msg):
    buttons = getattr(msg, "buttons", None)
    if buttons is None:
        return None
    labels = []
    for row in buttons:
        for btn in row or []:
            labels.append(getattr(btn, "text", "") or "")
    return labels


def message_has_image(msg):
    if msg is None:
        return False
    if getattr(msg, "photo", None):
        return True
    mime = ""
    doc = getattr(msg, "document", None)
    if doc is not None:
        mime = getattr(doc, "mime_type", "") or ""
    if not mime:
        mime = getattr(getattr(msg, "file", None), "mime_type", "") or ""
    return str(mime).startswith("image/")


def message_timestamp(msg, now=None):
    if isinstance(msg, (int, float)):
        return float(msg)
    if msg is None:
        return now if now is not None else time.time()
    stamp = getattr(msg, "date", None)
    if stamp is None:
        return now if now is not None else time.time()
    if isinstance(stamp, (int, float)):
        return float(stamp)
    try:
        return float(stamp.timestamp())
    except Exception:
        return now if now is not None else time.time()


def message_is_stale(ts, now=None, max_age=None):
    """A notice older than the SMS window cannot be matched, so it is not retried."""
    if ts is None:
        return False
    now = time.time() if now is None else now
    max_age = (SMS_MAX_AGE_MS / 1000.0) if max_age is None else max_age
    return (now - float(ts)) > max_age


def scan_skip_reason(text, keywords, button_labels, approve_label, message_ts, now=None):
    """Why a history message is ignored. None when it should still be handled."""
    if not is_payment_notice(text, keywords):
        return "not_payment"
    if message_is_stale(message_ts, now=now):
        return "stale"
    if not approve_button_pending(button_labels, approve_label):
        return "confirmed"
    return None


def shop_stats_key(shop):
    """Value stored on a transaction. The shop row matches bot.username, not the display label."""
    for field in ("tg", "bale"):
        name = (shop.get(field) or "").strip().lstrip("@")
        if name:
            return name
    return (shop.get("name") or "").strip()


def shop_for_telegram(tg_index, shops, username, sender_id):
    """The configured shop. Display name and @username are the same bot, never two shops."""
    uname = (username or "").strip().lstrip("@").lower()
    if uname and uname in (tg_index or {}):
        return tg_index[uname]
    sid = str(sender_id or "").strip()
    if not sid:
        return None
    for shop in shops or []:
        if str(shop.get("tg_id") or "") == sid:
            return shop
    return None


def notice_key(text, rial=None, message_id=None, shop_id=None, message_ts=None):
    """Stable id for one payment. Tracking code wins; otherwise the Telegram message id."""
    code = extract_tracking_code(text or "")
    if code:
        return "track:" + code
    if message_id:
        return "msg:%s:%s" % (shop_id or "", message_id)
    return dedupe_key(text, rial, now=message_ts)


def pick_receipt_photo(rows, notice_ts, window=PHOTO_WINDOW_SEC):
    """Nearest receipt photo in the window, preferring one that arrived before the notice."""
    before = []
    after = []
    for row in rows or []:
        if not row.get("photo"):
            continue
        ts = row.get("ts")
        if ts is None or notice_ts is None:
            continue
        dist = float(notice_ts) - float(ts)
        if abs(dist) > window:
            continue
        (before if dist >= -2 else after).append((abs(dist), row))
    pool = before or after
    if not pool:
        return None
    pool.sort(key=lambda item: item[0])
    return pool[0][1]


def context_text_for(rows, notice_ts, notice_id=None, window=PHOTO_WINDOW_SEC):
    """Nearby bot text, used only to cross-check the amount read from the photo."""
    parts = []
    for row in rows or []:
        if notice_id is not None and row.get("id") == notice_id:
            continue
        ts = row.get("ts")
        if ts is None or notice_ts is None or abs(float(notice_ts) - float(ts)) > window:
            continue
        text = (row.get("text") or "").strip()
        if text:
            parts.append(text)
    return "\n".join(parts)


def exc_text(exc):
    text = str(exc).strip()
    if text:
        return text
    return type(exc).__name__ or "خطای نامشخص"


def release_session(client):
    close = getattr(getattr(client, "session", None), "close", None)
    if not close:
        return
    try:
        close()
    except Exception:
        pass


async def wait_bounded(awaitable, timeout):
    """Wait, but do not sit forever if the inner task ignores cancellation."""
    task = asyncio.ensure_future(awaitable)
    try:
        done, _pending = await asyncio.wait({task}, timeout=timeout)
    except asyncio.CancelledError:
        task.cancel()
        raise
    if task not in done:
        task.cancel()
        raise TimeoutError("TimeoutError")
    return task.result()


async def abandon_telegram(client, waiter=None, scan_task=None, timeout=8):
    """Close a dead Telegram client. False means disconnect did not finish."""
    if client is None:
        return True
    tasks = [task for task in (scan_task, waiter) if task is not None and not task.done()]
    for task in tasks:
        task.cancel()
    disconnect = getattr(client, "disconnect", None)
    disconnect_ok = True
    if disconnect is not None:
        try:
            await wait_bounded(disconnect(), timeout)
        except Exception:
            disconnect_ok = False
    for task in tasks:
        if not task.done():
            task.cancel()
            try:
                await wait_bounded(task, min(2, timeout))
            except Exception:
                pass
    try:
        connected = bool(client.is_connected())
    except Exception:
        connected = True
    if connected or not disconnect_ok:
        release_session(client)
        return False
    return True


def bind_receipt_photo(photo_at, payment_at, window=PHOTO_WINDOW_SEC):
    """How a receipt photo relates to the payment message. None if missing or too far apart."""
    if photo_at is None or payment_at is None:
        return None
    if abs(payment_at - photo_at) > window:
        return None
    return "before" if photo_at <= payment_at else "after"


def diagnose_sms(activity, rial, cards):
    """Persian reason the bank SMS did not match. None when a match exists."""
    try:
        sms_list = json.loads(activity.getSmsInboxJson())
    except Exception as exc:
        return "خواندن پیامک ممکن نشد: %s" % exc
    if not sms_list:
        return "هیچ پیامکی در صندوق نیست"
    now_ms = int(time.time() * 1000)
    hints = [c.get("sender") or "" for c in cards if c.get("sender")]
    fresh = old = used = 0
    wrong_amount = None
    for sms in sms_list:
        sms_id = str(sms.get("id", ""))
        sender = sms.get("sender") or ""
        body = sms.get("body") or ""
        date_ms = sms.get("date") or 0
        if sms_id in _used_sms_ids:
            used += 1
            continue
        if date_ms and now_ms - date_ms > SMS_MAX_AGE_MS:
            old += 1
            continue
        fresh += 1
        for card in cards:
            hint = card.get("sender") or ""
            if hint and sender_matches(hint, sender) and not amount_matches(body, rial, card.get("rule")):
                wrong_amount = sender
    if wrong_amount:
        return "پیامک از %s آمد ولی مبلغ دقیقاً %s ریال نبود" % (wrong_amount, f"{rial:,}")
    if fresh == 0 and old:
        return "پیامک تازه نیست (قدیمی‌تر از ۳۰ دقیقه: %d)" % old
    if fresh == 0 and used:
        return "پیامک‌های موجود قبلاً برای پرداخت دیگری مصرف شده‌اند"
    return "پیامک تازه‌ای از سرشماره %s پیدا نشد" % ("، ".join(hints) or "کارت‌ها")


def approve_button_label(rows):
    """First inline/reply button whose label means 'approve', or None."""
    for row in rows or []:
        for btn in row:
            label = btn.get("text") if isinstance(btn, dict) else str(btn or "")
            if label_already_confirmed(label):
                continue
            if any(w in label for w in _APPROVE_BUTTON_WORDS):
                return label
    return None


def combine_channel_approvals(results):
    """
    OR across messenger channels.

    Each result is {channel, configured, reachable, approved}.
    - Unconfigured channels are ignored.
    - Unreachable channels are ignored and must not veto the other channel.
    - The receipt is approved when at least one configured, reachable channel approved.
    """
    for r in results or []:
        if not r.get("configured"):
            continue
        if r.get("reachable") is False:
            continue
        if r.get("approved"):
            return True
    return False


def channel_still_pending(results):
    """True when a configured channel has not been asked yet (no prompt) and nobody approved."""
    if combine_channel_approvals(results):
        return False
    return any(r.get("configured") and r.get("pending") and r.get("reachable") is not False for r in results or [])


def same_chat(got, want):
    if want is None or str(want).strip() == "":
        return True
    a = str(got).strip().lstrip("@").lower()
    b = str(want).strip().lstrip("@").lower()
    return a == b


def match_bot(bots, username, sender_id, text):
    uname = (username or "").strip().lstrip("@").lower()
    if uname and uname in bots:
        return bots[uname]
    sid = str(sender_id or "")
    if sid:
        for bot in bots.values():
            if bot.get("bot_id") and bot["bot_id"] == sid:
                return bot
    low = (text or "").lower()
    for name, bot in bots.items():
        if ("@" + name) in low:
            return bot
    if len(bots) == 1:
        return next(iter(bots.values()))
    return None


def bale_approve_label(message):
    markup = (message or {}).get("reply_markup") or {}
    rows = markup.get("inline_keyboard") or markup.get("keyboard") or []
    return approve_button_label(rows)


def parse_bale_update(update):
    """Normalize a Bale Update (Telegram-shaped) into the fields the gateway needs."""
    update = update or {}
    cb = update.get("callback_query") or {}
    msg = update.get("message") or update.get("edited_message") or cb.get("message") or {}
    text = msg.get("text") or msg.get("caption") or ""
    if cb.get("data"):
        text = (text + "\n" + str(cb.get("data"))).strip()
    chat = msg.get("chat") or {}
    sender = msg.get("from") or cb.get("from") or {}
    chat_id = chat.get("id")
    if chat_id is None:
        chat_id = chat.get("username") or ""
    label = bale_approve_label(msg) or ""
    return {
        "text": text,
        "chat_id": "" if chat_id is None else str(chat_id),
        "message_id": msg.get("message_id"),
        "username": sender.get("username") or "",
        "sender_id": "" if sender.get("id") is None else str(sender.get("id")),
        "has_photo": bool(msg.get("photo")),
        "has_document": bool(msg.get("document")),
        "callback_id": cb.get("id") or "",
        "approve_label": label,
    }


# ------------------------------------------------------------------- Bale API

class BaleApiError(Exception):
    pass


def bale_method_url(base, token, method):
    """Bale's bot API is https://tapi.bale.ai/bot<token>/method — no slash after bot."""
    root = (base or "").rstrip("/")
    tok = (token or "").strip()
    if tok.lower().startswith("bot") and len(tok) > 3 and tok[3].isdigit():
        tok = tok[3:]
    if root.endswith("/bot"):
        return root + tok + "/" + method
    return root + "/" + tok + "/" + method


class BaleClient:
    """Minimal Telegram-compatible client for the Bale bot API."""

    def __init__(self, token, bases=None, urlopen=None):
        self.token = (token or "").strip()
        self.bases = list(bases or BALE_API_BASES)
        self._pinned = None
        self._urlopen = urlopen or urllib.request.urlopen

    @property
    def configured(self):
        return bool(self.token)

    def call(self, method, params=None, timeout=20):
        if not self.configured:
            raise BaleApiError("unconfigured")
        payload = json.dumps(params or {}).encode("utf-8")
        order = []
        if self._pinned:
            order.append(self._pinned)
        for base in self.bases:
            if base not in order:
                order.append(base)
        last = None
        for base in order:
            url = bale_method_url(base, self.token, method)
            req = urllib.request.Request(
                url,
                data=payload,
                headers={"Content-Type": "application/json", "Accept": "application/json"},
            )
            try:
                with self._urlopen(req, timeout=timeout) as resp:
                    raw = resp.read().decode("utf-8")
                parsed = json.loads(raw)
            except urllib.error.HTTPError as e:
                raw = e.read().decode("utf-8", "replace")
                try:
                    parsed = json.loads(raw)
                except Exception:
                    last = e
                    continue
                if isinstance(parsed, dict) and parsed.get("ok") is False:
                    raise BaleApiError(parsed.get("description") or "bale error")
                last = e
                continue
            except BaleApiError:
                raise
            except Exception as e:
                last = e
                continue
            if isinstance(parsed, dict) and parsed.get("ok"):
                self._pinned = base
                return parsed.get("result")
            if isinstance(parsed, dict) and parsed.get("ok") is False:
                raise BaleApiError(parsed.get("description") or "bale error")
            last = BaleApiError("bad response")
        raise BaleApiError("unreachable: %s" % last)


def bale_check_token(token):
    """Used by the settings screen. Never raises; returns a JSON string."""
    try:
        me = BaleClient(token).call("getMe", timeout=15)
        me = me or {}
        name = ((me.get("first_name") or "") + (" " + me.get("last_name") if me.get("last_name") else "")).strip()
        return json.dumps({
            "ok": True,
            "id": "" if me.get("id") is None else str(me.get("id")),
            "username": me.get("username") or "",
            "name": name or "بازوی بله",
        })
    except BaleApiError as e:
        return json.dumps({"ok": False, "message": str(e)})
    except Exception as e:
        return json.dumps({"ok": False, "message": str(e)})


def _as_chat_id(raw):
    s = str(raw).strip()
    if re.fullmatch(r"-?\d+", s):
        return int(s)
    return s


def _bale_send_approval(client, prompt):
    """Confirm a receipt on Bale. Either answering the callback or replying counts."""
    prompt = prompt or {}
    ok = False
    errors = []
    if prompt.get("callback_id"):
        try:
            client.call("answerCallbackQuery", {
                "callback_query_id": prompt["callback_id"],
                "text": "تایید شد",
            })
            ok = True
        except BaleApiError as e:
            errors.append(str(e))
    label = (prompt.get("approve_label") or "").strip() or "تایید"
    payload = {"chat_id": _as_chat_id(prompt.get("chat_id")), "text": label}
    if prompt.get("message_id"):
        payload["reply_to_message_id"] = prompt["message_id"]
    try:
        client.call("sendMessage", payload)
        ok = True
    except BaleApiError as e:
        errors.append(str(e))
    if not ok:
        raise BaleApiError("; ".join(errors) or "bale approve failed")


# ------------------------------------------------------------- Telegram login

def _get_hash_file(work_dir):
    return os.path.join(work_dir, "virapay_phone_code_hash.txt")


def check_session_status(work_dir, api_id=None, api_hash=None):
    """Checks if the session is currently authorized and returns user info."""
    session_path = os.path.join(work_dir, "virapay_session")
    if not os.path.exists(session_path + ".session"):
        return json.dumps({"connected": False, "message": "no_session"})

    aid, ahash = _resolve_credentials(api_id, api_hash)
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    client = TelegramClient(session_path, aid, ahash, loop=loop)

    async def _check():
        await client.connect()
        auth = await client.is_user_authorized()
        user_info = None
        if auth:
            me = await client.get_me()
            name = (me.first_name or "") + (" " + me.last_name if me.last_name else "")
            user_info = {
                "id": str(me.id),
                "name": name.strip() or "کاربر تلگرام",
                "username": me.username or "",
                "phone": me.phone or ""
            }
        await client.disconnect()
        return json.dumps({"connected": auth, "user": user_info})

    try:
        return loop.run_until_complete(_check())
    except Exception as e:
        return json.dumps({"connected": False, "error": str(e)})


def logout_session(work_dir):
    """Removes session database to allow clean re-login or switching accounts."""
    session_path = os.path.join(work_dir, "virapay_session")
    for ext in [".session", ".session-journal"]:
        p = session_path + ext
        if os.path.exists(p):
            try:
                os.remove(p)
            except Exception:
                pass
    hash_p = _get_hash_file(work_dir)
    if os.path.exists(hash_p):
        try:
            os.remove(hash_p)
        except Exception:
            pass
    return json.dumps({"status": "logged_out", "message": "اتصال تلگرام با موفقیت قطع شد."})


def send_login_code(work_dir, api_id=None, api_hash=None, phone=None):
    global _phone_code_hash
    aid, ahash = _resolve_credentials(api_id, api_hash)
    phone = (phone or "").strip()
    if not phone:
        return json.dumps({"status": "error", "message": "لطفاً شماره موبایل را وارد نمایید."})

    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    _wake_event = asyncio.Event()
    session_path = os.path.join(work_dir, "virapay_session")
    client = TelegramClient(session_path, aid, ahash, loop=loop)

    async def _send():
        global _phone_code_hash
        await client.connect()
        if await client.is_user_authorized():
            me = await client.get_me()
            name = (me.first_name or "") + (" " + me.last_name if me.last_name else "")
            await client.disconnect()
            return json.dumps({
                "status": "already_authorized",
                "message": f"اکانت تلگرام از قبل متصل است: {name.strip()}",
                "user": {
                    "id": str(me.id),
                    "name": name.strip(),
                    "username": me.username or ""
                }
            })

        sent = await client.send_code_request(phone)
        _phone_code_hash = sent.phone_code_hash
        try:
            with open(_get_hash_file(work_dir), "w", encoding="utf-8") as f:
                f.write(_phone_code_hash)
        except Exception:
            pass
        await client.disconnect()
        return json.dumps({
            "status": "code_sent",
            "message": "کد ورود به تلگرام شما ارسال شد. لطفاً آن را وارد نمایید."
        })

    try:
        return loop.run_until_complete(_send())
    except Exception as e:
        return json.dumps({"status": "error", "message": f"خطا در ارسال کد: {str(e)}"})


def verify_login_code(work_dir, api_id=None, api_hash=None, phone=None, code_input=None, password_input=None):
    global _phone_code_hash
    aid, ahash = _resolve_credentials(api_id, api_hash)
    phone = (phone or "").strip()
    raw_code = (code_input or "").strip()
    password = (password_input or "").strip() if password_input else None

    # Support legacy space-separated syntax "CODE PASSWORD" if password_input was empty
    if " " in raw_code and not password:
        parts = raw_code.split(None, 1)
        code = parts[0].strip()
        password = parts[1].strip()
    else:
        code = raw_code

    if not code:
        return json.dumps({"status": "error", "message": "لطفاً کد ورود را وارد نمایید."})

    if not _phone_code_hash:
        try:
            hash_file = _get_hash_file(work_dir)
            if os.path.exists(hash_file):
                with open(hash_file, "r", encoding="utf-8") as f:
                    _phone_code_hash = f.read().strip()
        except Exception:
            pass

    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    session_path = os.path.join(work_dir, "virapay_session")
    client = TelegramClient(session_path, aid, ahash, loop=loop)

    async def _verify():
        await client.connect()

        # Check if already authorized
        if await client.is_user_authorized():
            me = await client.get_me()
            name = (me.first_name or "") + (" " + me.last_name if me.last_name else "")
            await client.disconnect()
            return json.dumps({
                "status": "success",
                "message": f"اکانت تلگرام از قبل متصل است ({name.strip()})",
                "user": {"id": str(me.id), "name": name.strip(), "username": me.username or ""}
            })

        # Try sign in with code
        try:
            await client.sign_in(phone=phone, code=code, phone_code_hash=_phone_code_hash)
        except SessionPasswordNeededError:
            # Two-Step Verification is active on this Telegram account
            if not password:
                await client.disconnect()
                return json.dumps({
                    "status": "2fa_needed",
                    "message": "اکانت شما دارای تایید دو مرحله‌ای (رمز دوم) است. لطفاً رمز دوم تلگرام خود را وارد کرده و مجدداً دکمه تایید را بزنید."
                })
            try:
                await client.sign_in(password=password)
            except Exception as pe:
                await client.disconnect()
                return json.dumps({
                    "status": "2fa_failed",
                    "message": f"رمز دوم وارد شده اشتباه است: {str(pe)}"
                })

        # Check if authorization succeeded
        if await client.is_user_authorized():
            me = await client.get_me()
            name = (me.first_name or "") + (" " + me.last_name if me.last_name else "")
            try:
                hash_file = _get_hash_file(work_dir)
                if os.path.exists(hash_file):
                    os.remove(hash_file)
            except Exception:
                pass
            await client.disconnect()
            return json.dumps({
                "status": "success",
                "message": f"اکانت تلگرام با موفقیت متصل شد! ({name.strip()})",
                "user": {"id": str(me.id), "name": name.strip(), "username": me.username or ""}
            })
        else:
            await client.disconnect()
            return json.dumps({
                "status": "error",
                "message": "کد ورود نامعتبر است یا منقضی شده است."
            })

    try:
        return loop.run_until_complete(_verify())
    except Exception as e:
        return json.dumps({"status": "error", "message": f"خطا در تایید: {str(e)}"})

# -------------------------------------------------------------------- gateway

def notify_inbox_changed():
    """Called from Android when an SMS arrives or the inbox changes. Wakes the 15 s loops."""
    return _signal_wake()


def notify_network_restored():
    """Called from Android when connectivity is validated again. Wakes pending retries."""
    return _signal_wake()


def _signal_wake():
    loop, ev = _gw_loop, _wake_event
    if loop is None or ev is None:
        return False
    def _set():
        global _wake_seq
        _wake_seq += 1
        ev.set()
    try:
        loop.call_soon_threadsafe(_set)
        return True
    except Exception:
        return False


async def wait_for_work(seconds):
    """Sleep up to `seconds`, but return immediately on notify_* or stop."""
    ev = _wake_event
    if ev is None:
        left = float(seconds)
        while left > 0 and not _stop_requested:
            step = min(1.0, left)
            await asyncio.sleep(step)
            left -= step
        return False
    start = _wake_seq
    ev.clear()
    if _stop_requested or _wake_seq != start:
        return True
    try:
        await asyncio.wait_for(ev.wait(), timeout=float(seconds))
        ev.clear()
        return True
    except asyncio.TimeoutError:
        ev.clear()
        return _wake_seq != start


def stop_gateway():
    """Called by the Android service on stop: ends both the Telegram and Bale user sessions."""
    global _stop_requested
    _stop_requested = True
    _signal_wake()
    loop, client, bale_user = _gw_loop, _gw_client, _bale_user

    async def _stop():
        if client is not None:
            await client.disconnect()
        if bale_user is not None:
            await bale_user.stop()

    if loop is None:
        return
    try:
        asyncio.run_coroutine_threadsafe(_stop(), loop)
    except Exception:
        pass


def _extract_order_rial(text):
    """Extracts deposit amount in Rial from order text."""
    norm = _normalize(text)
    # 1. Match "به مبلغ «12,000 تومان»" or "مبلغ: 12,000 تومان"
    m = re.search(r"(?:مبلغ|قیمت)?\s*[«:]?\s*([\d,]+)\s*تومان", norm)
    if m:
        toman = int(m.group(1).replace(",", ""))
        return toman * 10
    # 2. Match Rial
    m_rial = re.search(r"(?:مبلغ|قیمت)?\s*[«:]?\s*([\d,]+)\s*ریال", norm)
    if m_rial:
        return int(m_rial.group(1).replace(",", ""))
    # 3. Fallback to any number preceding تومان
    m_fallback = re.search(r"([\d,]+)\s*تومان", norm)
    if m_fallback:
        return int(m_fallback.group(1).replace(",", "")) * 10
    return None


def _fresh_order(rial):
    return {
        "rial": rial,
        "has_receipt": False,
        "prompts": {},
        "checking": False,
        "done": False,
    }


def _remember_order(orders_state, bot, text, activity, channel_label):
    if not is_order_text(text):
        return False
    rial = _extract_order_rial(text)
    if not rial:
        return False
    key = bot["id"]
    existing = orders_state.get(key)
    if existing and not existing.get("done") and existing.get("rial") == rial:
        return True
    orders_state[key] = _fresh_order(rial)
    toman = rial // 10
    activity.appendLog("🔔 @%s: سفارش جدید (%s) / new order %s Tomans" % (bot["username"], channel_label, f"{toman:,}"))
    return True


def _remember_receipt(orders_state, bot, activity, channel_label):
    order = orders_state.get(bot["id"])
    if not order or order.get("done"):
        return
    order["has_receipt"] = True
    activity.appendLog("📸 @%s: فیش از %s / receipt photo received" % (bot["username"], channel_label))


async def _click_approve(event, approve_label=None):
    """Press only the configured approve button. Never the first button, رد, or بلاک."""
    seen = []
    for r_idx, row in enumerate(event.buttons or []):
        for c_idx, btn in enumerate(row):
            btext = getattr(btn, "text", "") or ""
            seen.append(btext)
            if button_is_approve(btext, approve_label):
                await event.click(r_idx, c_idx)
                return True, btext
    return False, " | ".join(seen) if seen else "بدون دکمه"


async def _confirm_telegram(event):
    if event is None:
        return {"channel": "telegram", "configured": True, "reachable": True, "approved": False, "pending": True}
    try:
        if getattr(event, "buttons", None):
            await _click_approve(event)
        # A matched SMS counts as approved on Telegram even when the bot has no buttons
        # (same behaviour as before). A thrown click is "unreachable", not a veto.
        return {"channel": "telegram", "configured": True, "reachable": True, "approved": True}
    except Exception as e:
        return {"channel": "telegram", "configured": True, "reachable": False, "approved": False, "error": str(e)}


async def _confirm_bale(client, prompt):
    if client is None or not getattr(client, "configured", False):
        return {"channel": "bale", "configured": False, "reachable": False, "approved": False}
    if not prompt:
        return {"channel": "bale", "configured": True, "reachable": True, "approved": False, "pending": True}
    try:
        await asyncio.to_thread(_bale_send_approval, client, prompt)
        return {"channel": "bale", "configured": True, "reachable": True, "approved": True}
    except Exception as e:
        return {"channel": "bale", "configured": True, "reachable": False, "approved": False, "error": str(e)}


async def _approve_both(order, tg_enabled, bale_client):
    """Ask every configured channel. One failure must not skip the other."""
    results = []
    if not tg_enabled:
        results.append({"channel": "telegram", "configured": False, "reachable": False, "approved": False})
    else:
        results.append(await _confirm_telegram(order.get("prompts", {}).get("telegram")))
    results.append(await _confirm_bale(bale_client, order.get("prompts", {}).get("bale")))
    return results


def _set_channel(activity, name, state):
    """Push one channel's state. Android folds telegram, bale and api into one lamp."""
    try:
        activity.setChannelConnection(name, state)
    except Exception:
        try:
            activity.setConnection(state)
        except Exception:
            pass


def health_interval_seconds():
    """How often a live link is probed and a dead one is opened again."""
    return LINK_CHECK_SECONDS


def classify_http_health(status, error=None):
    """connected, auth (token rejected or clock skew) or down (network / other HTTP)."""
    if error and error != "clock_skew":
        return "down"
    if status in (401, 403):
        return "auth"
    if isinstance(status, int) and 200 <= int(status) < 300:
        return "connected"
    return "down"


def safe_vitrin_url(url):
    """HTTPS only, no userinfo, so a token is not sent to a surprise host."""
    raw = (url or "").strip()
    parsed = urllib.parse.urlparse(raw)
    if parsed.scheme != "https" or not parsed.netloc:
        return None
    if parsed.username or parsed.password:
        return None
    return raw


def vitrin_ping_payload(store_name):
    return {"event": "ping", "source": "virapay", "store": store_name or ""}


def vitrin_payment_payload(store_name, rial, sms_id, sender, card_last4="", occurred_at=0, tracking="", sms_card_last4="", payer_last4="",
                           sms_account_last4=""):
    """Deposit notice. The SMS body and the full card number never leave the phone.

    `card_last4` is the configured card only when the SMS belongs to exactly one card (else "").
    `sms_account_last4` is the 4-digit group printed in the SMS that identifies the destination."""
    rial = int(rial)
    payload = {
        "event": "payment",
        "source": "virapay",
        "store": store_name or "",
        "rial": rial,
        "toman": rial // 10,
        "sms_id": str(sms_id or ""),
        "sender": sender or "",
        "card_last4": card_last4 or "",
    }
    if int(occurred_at or 0) > 0:
        payload["occurred_at"] = int(occurred_at)
    if tracking:
        payload["tracking"] = str(tracking)
    if sms_card_last4:
        payload["sms_card_last4"] = str(sms_card_last4)
    if sms_account_last4:
        payload["sms_account_last4"] = str(sms_account_last4)
    if payer_last4:
        payload["payer_last4"] = str(payer_last4)
    return payload


def inquiry_url(api_url):
    """The site's /inquiry route beside the existing /hook URL."""
    url = (api_url or "").strip()
    if url.endswith("/hook/"):
        return url[:-6] + "/inquiry"
    if url.endswith("/hook"):
        return url[:-5] + "/inquiry"
    return url.rstrip("/") + "/inquiry"


def inquiry_payload(store_name, rial, sms_id, sender, card_last4="", occurred_at=0, tracking="", sms_card_last4="", payer_last4="",
                    sms_account_last4=""):
    """Same fields as the payment webhook. Only `event` is `inquiry`."""
    payload = vitrin_payment_payload(
        store_name, rial, sms_id, sender, card_last4, occurred_at, tracking,
        sms_card_last4, payer_last4, sms_account_last4,
    )
    payload["event"] = "inquiry"
    return payload


def classify_inquiry(status, body, error):
    """yes | no | unknown | error. Never yes on a failure.

    unknown = a final non-answer (old plugin 404, or ambiguous). error = try again
    (timeout, 401, 409, 429, 5xx). The customer may enter the payment time a few seconds later.
    """
    if error or status is None:
        return "error"
    try:
        code = int(status)
    except (TypeError, ValueError):
        return "error"
    if code == 404:
        return "unknown"
    if code != 200:
        return "error"
    if not isinstance(body, dict) or body.get("ok") is not True:
        return "error"
    match = str(body.get("match") or "").strip().lower()
    if match == "yes":
        return "yes"
    if match == "no":
        return "no"
    return "unknown"


def resolve_shared_inquiry(owner_ids, vitrin_ids, answers, local_click_ids, pending_ids):
    """Where a shared-card SMS goes after each vitrin site has been asked.

    No vitrin owner: the beta8 click-bot rule (`shared_decision`).
    Otherwise ("send", shop_id) only when exactly one site said yes, every other site said no,
    and no click-bot has an open order of this amount. A server-confirmed bot among the owners,
    an `ambiguous` answer, or any error/404/timeout stays ("review", None).
    """
    owners = list(dict.fromkeys(owner_ids or []))
    vitrins = [sid for sid in owners if sid in set(vitrin_ids or [])]
    if not vitrins:
        return shared_decision(owners, local_click_ids, pending_ids)
    local = set(local_click_ids or [])
    asked = set(vitrins)
    if any(sid not in local and sid not in asked for sid in owners):
        return ("review", None)
    if any(answers.get(sid) == "error" for sid in vitrins):
        return ("retry", None)
    if any(answers.get(sid) not in ("yes", "no") for sid in vitrins):
        return ("review", None)
    yeses = [sid for sid in vitrins if answers.get(sid) == "yes"]
    bot_hits = [sid for sid in owners if sid in local and sid in set(pending_ids or [])]
    if len(yeses) == 1 and not bot_hits:
        return ("send", yeses[0])
    return ("review", None)


# ----------------------------------------------------------- transaction status

ST_CONFIRMED = "confirmed"   # the site confirmed the order (ViraCard `paid`, virabot `confirmed`)
ST_NO_MATCH = "no_match"     # the site stored the deposit but has no matching open order
ST_REVIEW = "review"         # the site put it in manual review (ViraCard `review`/`ambiguous`)
ST_SENT = "sent"             # delivered, the site did not say more (unknown reply, duplicate, VP1 only)
ST_FAILED = "failed"         # not delivered (yet); retried while the SMS is fresh
ST_EXPIRED = "expired"       # the SMS got older than 30 minutes before delivery succeeded

_RESULT_STATUS = {
    "paid": ST_CONFIRMED, "confirmed": ST_CONFIRMED,
    "waiting": ST_NO_MATCH, "stored": ST_NO_MATCH, "no_invoice": ST_NO_MATCH,
    "review": ST_REVIEW, "ambiguous": ST_REVIEW,
}


def site_result_status(result):
    """Stats status for a delivered deposit from the `result` word of the site's reply ('' if none)."""
    return _RESULT_STATUS.get(str(result or "").strip().lower(), ST_SENT)


def site_result_detail(status, body):
    order = (body or {}).get("order_id") or (body or {}).get("id_order") or ""
    if status == ST_CONFIRMED:
        return "سفارش %s با این واریز تأیید شد" % order if order else "سفارش با این واریز تأیید شد"
    if status == ST_NO_MATCH:
        return "سایت واریز را نگه داشت؛ سفارش منطبقی پیدا نشد"
    if status == ST_REVIEW:
        return "برای بررسی دستی در سایت ثبت شد"
    return "برای سایت ارسال شد"


def clock_is_skewed(date_header, now=None):
    """True when the HTTP Date header and this phone differ by more than the server's 300s skew window."""
    if not date_header:
        return False
    try:
        from email.utils import parsedate_to_datetime
        server = parsedate_to_datetime(str(date_header)).timestamp()
    except Exception:
        return False
    local = now if now is not None else time.time()
    return abs(float(local) - float(server)) > 300


def _header_date(resp):
    headers = getattr(resp, "headers", None)
    if not headers:
        return ""
    try:
        return headers.get("Date") or ""
    except Exception:
        return ""


def vitrin_outcome(status, body, error, tries):
    """What to do with a vitrin deposit after the signed POST.

    Returns (action, stats_status, detail): action is done | retry | auth | poison.
    A `busy` reply is a retry (the site did not store it); a 2xx reply is final even when no order matched.
    A 401 is «توکن رد شد» unless the response Date shows the phone clock is outside the 300s window."""
    if status in (401, 403):
        if error == "clock_skew":
            return "auth", ST_FAILED, "اختلاف ساعت"
        return "auth", ST_FAILED, "توکن رد شد"
    if error or status is None:
        return "retry", ST_FAILED, "سایت جواب نداد"
    if 200 <= status < 300:
        result = str((body or {}).get("result") or "").strip().lower() if isinstance(body, dict) else ""
        if result == "busy":
            return "retry", ST_FAILED, "سایت مشغول بود"
        st = site_result_status(result)
        return "done", st, site_result_detail(st, body)
    if status == 400:
        if tries >= 3:
            return "poison", ST_FAILED, "سایت واریز را نپذیرفت (۴۰۰)"
        return "retry", ST_FAILED, "سایت واریز را نپذیرفت (۴۰۰)"
    if status == 429:
        return "retry", ST_FAILED, "سایت درخواست را محدود کرد"
    return "retry", ST_FAILED, "خطای سایت (%s)" % status


def virapay_sign(token, timestamp, event_id, body):
    """HMAC-SHA256 of `timestamp.event_id.raw_body`. The header value is `sha256=<hex>`."""
    secret = (token or "").strip().encode("utf-8")
    message = ("%s.%s." % (timestamp, event_id)).encode("utf-8") + body
    return "sha256=" + hmac.new(secret, message, hashlib.sha256).hexdigest()


def get_bearer_json(url, token, timeout=15, urlopen=None):
    """GET JSON with the store token. Returns (status, body, error). Never raises.

    Present so a later open-invoice check can be turned on. The gateway does not call this:
    ViraNet does not return unpaid orders from the hook yet, and a missing list must not drop deposits.
    """
    target = safe_vitrin_url(url)
    if not target:
        return None, None, "bad_url"
    secret = (token or "").strip()
    if not secret:
        return None, None, "no_token"
    opener = urlopen or urllib.request.urlopen
    req = urllib.request.Request(
        target,
        headers={
            "Accept": "application/json",
            "Authorization": "Bearer " + secret,
            "User-Agent": "ViraPay",
        },
        method="GET",
    )
    try:
        with opener(req, timeout=timeout) as resp:
            status = int(getattr(resp, "status", None) or getattr(resp, "code", None) or 0)
            raw = resp.read()
            return status, raw.decode("utf-8", "replace"), None
    except urllib.error.HTTPError as exc:
        raw = b""
        try:
            raw = exc.read() or b""
        except Exception:
            raw = b""
        return int(exc.code), raw.decode("utf-8", "replace"), None
    except Exception as exc:
        return None, None, str(exc)


def parse_orders_body(status, body):
    """Open invoices, or None when this site does not publish them."""
    if int(status or 0) != 200 or not body:
        return None
    try:
        data = json.loads(body)
    except Exception:
        return None
    if not isinstance(data, dict) or data.get("event") != "orders":
        return None
    rows = data.get("orders")
    return rows if isinstance(rows, list) else []


def order_amounts(orders):
    """Rial amounts a deposit may match, including a toman figure stored as rial."""
    wanted = set()
    for order in orders or []:
        if not isinstance(order, dict):
            continue
        try:
            rial = int(order.get("rial") or 0)
            amount = int(order.get("amount") or 0)
        except (TypeError, ValueError):
            continue
        if rial > 0:
            wanted.add(rial)
        if amount > 0:
            wanted.add(amount)
            wanted.add(amount * 10)
    return wanted


def deposits_for_orders(deposits, orders):
    """Keep only SMS amounts that belong to an open invoice. An empty list filters everything out."""
    wanted = order_amounts(orders)
    return [row for row in deposits or [] if int(row.get("rial") or 0) in wanted]


def post_signed_json(url, token, payload, timeout=15, urlopen=None, now=None, event_id=None):
    """POST JSON with a bearer token and an HMAC signature. Returns (status, error). Never raises."""
    target = safe_vitrin_url(url)
    if not target:
        return None, "bad_url"
    secret = (token or "").strip()
    if not secret:
        return None, "no_token"
    opener = urlopen or urllib.request.urlopen
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    timestamp = str(int(now if now is not None else time.time()))
    eid = event_id or uuid.uuid4().hex
    req = urllib.request.Request(
        target,
        data=data,
        headers={
            "Content-Type": "application/json; charset=utf-8",
            "Accept": "application/json",
            "Authorization": "Bearer " + secret,
            "User-Agent": "ViraPay",
            "X-ViraPay-Timestamp": timestamp,
            "X-ViraPay-Id": eid,
            "X-ViraPay-Signature": virapay_sign(secret, timestamp, eid, data),
        },
        method="POST",
    )
    try:
        with opener(req, timeout=timeout) as resp:
            status = getattr(resp, "status", None) or getattr(resp, "code", None) or 0
            return int(status), None
    except urllib.error.HTTPError as exc:
        err = "clock_skew" if int(exc.code) in (401, 403) and clock_is_skewed(_header_date(exc)) else None
        return int(exc.code), err
    except Exception as exc:
        return None, str(exc)


def post_signed_json_body(url, token, payload, timeout=15, urlopen=None, now=None, event_id=None):
    """Same signed POST as post_signed_json (§3.2), but also returns the JSON body.

    Returns (status, body_dict_or_None, error). Never raises. The token is never logged."""
    target = safe_vitrin_url(url)
    if not target:
        return None, None, "bad_url"
    secret = (token or "").strip()
    if not secret:
        return None, None, "no_token"
    opener = urlopen or urllib.request.urlopen
    data = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")  # compact, as in the SPEC vector
    timestamp = str(int(now if now is not None else time.time()))
    eid = event_id or uuid.uuid4().hex
    req = urllib.request.Request(
        target,
        data=data,
        headers={
            "Content-Type": "application/json; charset=utf-8",
            "Accept": "application/json",
            "Authorization": "Bearer " + secret,
            "User-Agent": "ViraPay",
            "X-ViraPay-Timestamp": timestamp,
            "X-ViraPay-Id": eid,
            "X-ViraPay-Signature": virapay_sign(secret, timestamp, eid, data),
        },
        method="POST",
    )

    def _parse(raw):
        try:
            value = json.loads((raw or b"").decode("utf-8", "replace") or "null")
            return value if isinstance(value, dict) else None
        except Exception:
            return None

    try:
        with opener(req, timeout=timeout) as resp:
            status = getattr(resp, "status", None) or getattr(resp, "code", None) or 0
            return int(status), _parse(resp.read(65536)), None
    except urllib.error.HTTPError as exc:
        try:
            raw = exc.read(65536)
        except Exception:
            raw = b""
        err = "clock_skew" if int(exc.code) in (401, 403) and clock_is_skewed(_header_date(exc)) else None
        return int(exc.code), _parse(raw), err
    except Exception as exc:
        return None, None, str(exc)


def probe_destination(dest_json, app_version="", api_url="", api_token="", shop_name=""):
    """UI «تست HTTPS». bot: signed `ping` to deposit_api.php; wc: the existing vitrin ping to /hook.

    Returns a JSON string {ok, status, mode, error, last_vp1_ping, server_time}. Never returns a secret."""
    try:
        raw = json.loads(dest_json)
    except Exception:
        return json.dumps({"ok": False, "error": "config"})
    if (raw.get("kind") or "") == "wc":
        status, error = post_signed_json(api_url, api_token, vitrin_ping_payload(shop_name))
        shown = "اختلاف ساعت" if error == "clock_skew" else (error or "")
        return json.dumps({"ok": classify_http_health(status, error) == "connected", "status": status,
                           "error": shown, "mode": "deposit"})
    store = (raw.get("store") or "").upper()
    status, body, error = post_signed_json_body(
        dr.api_action_url(raw.get("api") or "", "ping"), raw.get("token") or "", dr.ping_body(store, app_version))
    mode, info = dr.decide_mode("legacy", status, body, error, store)
    if error == "clock_skew":
        shown = "اختلاف ساعت"
    else:
        shown = error or ((body or {}).get("error") if isinstance(body, dict) else "") or ""
    return json.dumps({
        "ok": status == 200 and isinstance(body, dict) and body.get("ok") is True,
        "status": status, "error": shown,
        "mode": mode, "last_vp1_ping": info.get("last_vp1_ping"), "server_time": info.get("server_time"),
    })


def extract_deposit_rial(body, rule=None):
    """Rials written as a deposit in one SMS. None for withdrawals or the wrong shape.

    A leading or trailing sign on the same line as the number decides deposit (+)
    vs withdrawal (-). Date, time, balance (مانده/موجودی) and account/card
    numbers are never amounts. A signed + amount is accepted on every learned
    path (plus, word, or empty sample).
    """
    rule = rule or {"plus": True, "word": None}
    amounts = list(_iter_amounts(body))
    plus_vals = [v for v, sign in amounts if sign == "+"]
    if plus_vals:
        return plus_vals[0]
    if any(sign == "-" for _v, sign in amounts):
        return None
    if rule.get("plus"):
        return None
    text = _normalize(body or "")
    low = text.lower()
    blocking = [word for word in _WITHDRAW_WORDS if word in low]
    if "واریز" in low:
        blocking = [word for word in blocking if word not in ("انتقال از", "خرید")]
    if blocking:
        return None
    word = rule.get("word")
    if word and word not in low:
        return None
    unsigned = [v for v, sign in amounts if not sign]
    return unsigned[0] if unsigned else None


def extract_sms_tracking(text):
    """Reference printed on a bank SMS. Empty when the SMS has none."""
    norm = _normalize(text or "")
    patterns = (
        r"(?:شماره\s*)?(?:کد\s*)?(?:پیگیری|رهگیری)\s*[:：\-]?\s*([A-Za-z0-9][A-Za-z0-9\-]{4,})",
        r"(?:شماره\s*)?مرجع\s*[:：\-]?\s*([A-Za-z0-9][A-Za-z0-9\-]{4,})",
        r"شماره\s*سند\s*[:：\-]?\s*([A-Za-z0-9][A-Za-z0-9\-]{4,})",
    )
    for pat in patterns:
        match = re.search(pat, norm)
        if match:
            return match.group(1)
    return ""


def extract_printed_groups(text):
    """Card / account groups printed in an SMS, in SMS order. Amounts are ignored.

    Each item is `{"last4": "2001", "prefix": "4047"}`. `prefix` is the leading
    digits when the SMS prints a masked form like `4047…2001` or `6037****1234`;
    it is the first four digits of a plain 16-digit card number. Amounts are ignored.

    Forms: 16 plain digits, `6037****1234`, `6037 **** 1234`, `4047…2001`, `4047..2001`,
    `4047xx2001`, `4047xxxxxxxxxx2001`."""
    norm = _normalize(text or "")
    hits = []
    for match in re.finditer(r"(?<![\d*])((?:\d{4}[\s\-]*){3}\d{4})(?!\d)", norm):
        digits = re.sub(r"\D", "", match.group(1))
        if len(digits) == 16:
            hits.append((match.start(), digits[-4:], digits[:4]))
    for match in re.finditer(r"(?<!\d)(\d{4})(?:[\s\-]*\*){2,}[\s\-]*(\d{4})(?!\d)", norm):
        hits.append((match.start(), match.group(2), match.group(1)))
    for match in re.finditer(r"(?<!\d)(\d{4})\*+(\d{4})(?!\d)", norm):
        hits.append((match.start(), match.group(2), match.group(1)))
    for match in _CARD_MASK_RE.finditer(norm):
        hits.append((match.start(), match.group(2), match.group(1)))
    found = []
    seen = set()
    for _pos, last4, prefix in sorted(hits, key=lambda item: item[0]):
        if last4 not in seen:
            seen.add(last4)
            found.append({"last4": last4, "prefix": prefix or ""})
    return found


def extract_card_last4s(text):
    """Last four digits of card / account numbers printed in an SMS, in SMS order."""
    return [g["last4"] for g in extract_printed_groups(text)]


def _digits4(value):
    """Last four digits of any card/account text, or ''."""
    digits = re.sub(r"\D", "", _normalize(str(value or "")))
    return digits[-4:] if len(digits) >= 4 else ""


def _account_digits(card):
    """Normalized digits of the configured account (full number or legacy last-4)."""
    raw = card.get("account_number")
    if raw is None or str(raw).strip() == "":
        raw = card.get("account_last4") or ""
    return re.sub(r"\D", "", _normalize(str(raw)))


def card_identifiers(card):
    """Digits that identify a configured card inside a bank SMS: card last-4 and optional account last-4."""
    ids = []
    item = _digits4(card.get("number"))
    if item:
        ids.append(item)
    acc = _account_digits(card)
    if len(acc) >= 4:
        item = acc[-4:]
        if item not in ids:
            ids.append(item)
    return ids


def _printed_items(printed):
    """Normalize printed groups to dicts with last4 and optional prefix.

    Accepts last-4 strings (existing callers), dicts from extract_printed_groups,
    or (prefix, last4) tuples.
    """
    out = []
    seen = set()
    for item in printed or []:
        if isinstance(item, dict):
            last4 = str(item.get("last4") or "")
            prefix = str(item.get("prefix") or "")
        elif isinstance(item, (tuple, list)) and len(item) >= 2 and not isinstance(item, (str, bytes)):
            prefix, last4 = str(item[0] or ""), str(item[1] or "")
        else:
            last4, prefix = str(item or ""), ""
        if last4 and last4 not in seen:
            seen.add(last4)
            out.append({"last4": last4, "prefix": prefix})
    return out


def _printed_matches_card(group, card):
    """Last-4 equality, plus prefix vs start of the stored number when that number is long enough."""
    last4 = group["last4"]
    prefix = group.get("prefix") or ""
    candidates = []
    pan = re.sub(r"\D", "", _normalize(card.get("number") or ""))
    acc = _account_digits(card)
    if len(pan) >= 4:
        candidates.append(pan)
    if len(acc) >= 4:
        candidates.append(acc)
    for cand in candidates:
        if cand[-4:] != last4:
            continue
        if prefix and len(cand) >= len(prefix) + 4 and not cand.startswith(prefix):
            continue
        return True
    return False


def attribute_sms_card(printed, cards):
    """Which configured card (of one SMS sender) a deposit SMS belongs to. Never guesses.

    `printed` = last-4 strings or `{last4, prefix}` groups in SMS order; `cards` = that sender's cards.
    Returns a dict:
      card               the attributed card or None
      match              "digits" | "sender" | "ambiguous" | "none"
      dest_last4         printed digits that identify the destination ("" when unknown); used for VP1
      card_last4         last-4 of the attributed card's own number ("" when ambiguous or no number)
      sms_card_last4     dest digits when they equal that card's own number
      sms_account_last4  dest digits printed in the SMS (card or account digits)
      payer_last4        another printed group that is not ours (only when the destination is known)
    """
    groups = _printed_items(printed)
    items = [g["last4"] for g in groups]
    ids_of = [card_identifiers(card) for card in cards]
    hits = {}
    for group in groups:
        for index, card in enumerate(cards):
            if _printed_matches_card(group, card):
                hits.setdefault(index, group["last4"])
    out = {
        "card": None, "match": "none", "dest_last4": "", "card_last4": "",
        "sms_card_last4": "", "sms_account_last4": "", "payer_last4": "",
    }
    if len(hits) == 1:
        index, digits = next(iter(hits.items()))
        out["card"] = cards[index]
        out["match"] = "digits"
        out["dest_last4"] = digits
        mine = {x for ids in ids_of for x in ids}
        for item in items:
            if item != digits and item not in mine:
                out["payer_last4"] = item
                break
    elif len(hits) > 1:
        out["match"] = "ambiguous"
        return out
    else:
        if len(cards) == 1:
            out["card"] = cards[0]
            out["match"] = "sender"
        if len(items) == 1:
            out["dest_last4"] = items[0]
    card = out["card"]
    own = _digits4(card.get("number")) if card else ""
    out["card_last4"] = own
    out["sms_account_last4"] = out["dest_last4"]
    out["sms_card_last4"] = out["dest_last4"] if own and out["dest_last4"] == own else ""
    if not out["dest_last4"] and own:
        out["dest_last4"] = own
    return out


def classify_sms_cards(last4s, dest_last4):
    """(destination last4 confirmed by the SMS, payer last4).

    A single last4 that is not the shop card is the other party. It must not be
    reported as the destination, or the site will reject an otherwise matching deposit.
    """
    items = []
    for item in last4s or []:
        if item and item not in items:
            items.append(item)
    dest = dest_last4 or ""
    if dest and dest in items:
        rest = [item for item in items if item != dest]
        return dest, (rest[0] if rest else "")
    if dest:
        return "", (items[0] if items else "")
    if len(items) >= 2:
        return items[0], items[1]
    if len(items) == 1:
        return "", items[0]
    return "", ""


MAX_CARDS_PER_SHOP = 10
SHARED_REVIEW_DETAIL = "کارت مشترک چند فروشگاه (%s)؛ برای جلوگیری از تأیید دوباره، خودکار ارسال یا تأیید نشد. دستی بررسی کنید."


def card_key(card):
    """Stable identity of one configured card: the app's card id, else number|sender|account digits."""
    cid = str(card.get("id") or "").strip()
    if cid:
        return "id:" + cid
    number = re.sub(r"\D", "", _normalize(str(card.get("number") or "")))
    sender = (card.get("sender") or "").strip().lower()
    return f"n:{number!s}|{sender!s}|{_account_digits(card)!s}"


def route_sms(printed, sender_cards, links):
    """Which card and which shops one deposit SMS belongs to, across ALL shops.

    `sender_cards` = every configured card with this SMS sender (each card once, even if shared);
    `links` = card key -> [shop id, ...] in shop order.
    Returns (pick, shop_ids). A card found by its printed digits routes only to its own shops.
    Without a unique card, every shop that has a card of this sender could own the SMS."""
    pick = attribute_sms_card(printed, sender_cards)
    owners = []
    if pick["card"] is not None:
        for sid in links.get(pick["card"].get("key") or card_key(pick["card"]), []):
            if sid not in owners:
                owners.append(sid)
    else:
        for card in sender_cards:
            for sid in links.get(card.get("key") or card_key(card), []):
                if sid not in owners:
                    owners.append(sid)
    return pick, owners


def shared_decision(owner_ids, local_click_ids, pending_ids):
    """Safety rule for one SMS whose card is linked to several shops (never guesses, never confirms twice).

    owner_ids        shops the SMS may belong to
    local_click_ids  owners that confirm by clicking in their bot chat (their open orders are known here)
    pending_ids      owners that have an open order of exactly this amount
    Returns ("single", shop_id) or ("review", None).
    A site or a server-confirmed bot decides on its own the moment it receives a payment, and it has no
    dry-run, so a shared SMS is never sent to any of them automatically. Only when every owner is a
    click-mode bot and exactly one has an open order of this amount is that one confirmed."""
    owners = list(dict.fromkeys(owner_ids or []))
    if len(owners) == 1:
        return ("single", owners[0])
    if not owners:
        return ("review", None)
    if any(sid not in set(local_click_ids or []) for sid in owners):
        return ("review", None)
    hits = [sid for sid in owners if sid in set(pending_ids or [])]
    if len(hits) == 1:
        return ("single", hits[0])
    return ("review", None)


def match_bank_sms_all(activity, expected_rial, sender_hint, rule=None):
    """Every unconsumed deposit SMS of this sender and exact amount: [(body, sms_id), ...]."""
    out = []
    try:
        sms_list = json.loads(activity.getSmsInboxJson())
    except Exception:
        return out
    now_ms = int(time.time() * 1000)
    for sms in sms_list:
        sms_id = str(sms.get("id", ""))
        sender = sms.get("sender", "")
        body = sms.get("body", "")
        date_ms = sms.get("date", 0)
        if sms_id in _used_sms_ids:
            continue
        if date_ms and now_ms - date_ms > SMS_MAX_AGE_MS:
            continue
        if (
            sender_hint
            and sender_matches(sender_hint, sender)
            and not dr.is_sensitive_sms(body)
            and amount_matches(body, expected_rial, rule)
        ):
            out.append((body, sms_id))
    return out


def fresh_deposits(activity, sender, rule, now_ms=None):
    """Unconsumed deposit SMS from this sender. Each item is a dict, never the raw body."""
    hint = (sender or "").strip().lower()
    if not hint:
        return []
    try:
        inbox = json.loads(activity.getSmsInboxJson())
    except Exception:
        return []
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    found = []
    for sms in inbox:
        sms_id = str(sms.get("id", ""))
        if not sms_id or sms_id in _used_sms_ids:
            continue
        date_ms = sms.get("date") or 0
        if date_ms and now_ms - date_ms > SMS_MAX_AGE_MS:
            continue
        who = (sms.get("sender") or "")
        if not sender_matches(hint, who):
            continue
        body = sms.get("body") or ""
        rial = dr.deposit_rial(body, rule, extract_deposit_rial)
        if rial:
            found.append({
                "sms_id": sms_id,
                "rial": int(rial),
                "occurred_at": int(int(date_ms) / 1000) if date_ms else 0,
                "tracking": extract_sms_tracking(body),
                "card_last4s": extract_card_last4s(body),
                "printed": extract_printed_groups(body),
            })
    return found


def safe_fresh_deposits(activity, sender, rule, now_ms=None):
    """fresh_deposits() for the automatic-confirmation route: deposit-only, never OTP/password/code SMS.

    Each item is a dict of extracted fields; the SMS body is never returned."""
    hint = (sender or "").strip().lower()
    if not hint:
        return []
    try:
        inbox = json.loads(activity.getSmsInboxJson())
    except Exception:
        return []
    now_ms = int(time.time() * 1000) if now_ms is None else now_ms
    found = []
    for sms in inbox:
        sms_id = str(sms.get("id", ""))
        if not sms_id or sms_id in _used_sms_ids:
            continue
        date_ms = sms.get("date") or 0
        if date_ms and now_ms - date_ms > SMS_MAX_AGE_MS:
            continue
        who = (sms.get("sender") or "")
        if not sender_matches(hint, who):
            continue
        body = sms.get("body") or ""
        rial = dr.deposit_rial(body, rule, extract_deposit_rial)
        if rial:
            found.append({
                "sms_id": sms_id,
                "rial": int(rial),
                "ts": int(int(date_ms) / 1000) if date_ms else 0,
                "tracking": extract_sms_tracking(body),
                "card_last4s": extract_card_last4s(body),
                "printed": extract_printed_groups(body),
                "sender": who,
            })
    return found
_TRACK_PATTERNS = (
    r"کد\s*پیگیری\s*پرداخت\s*[:：\-]?\s*([0-9A-Za-z][0-9A-Za-z\-]{3,})",
    r"کد\s*پیگیری\s*[:：\-]?\s*([0-9A-Za-z][0-9A-Za-z\-]{3,})",
)


def extract_tracking_code(text):
    """Shared payment tracking code (کد پیگیری پرداخت) present on both platforms."""
    norm = _normalize(text)
    for pat in _TRACK_PATTERNS:
        m = re.search(pat, norm)
        if m:
            return m.group(1)
    return None


def dedupe_key(text, rial=None, now=None):
    """Prefer the tracking code. Fall back to amount plus a 10-minute bucket."""
    code = extract_tracking_code(text)
    if code:
        return "track:" + code
    if not rial:
        return None
    bucket = int((now if now is not None else time.time()) // 600)
    return "amt:%s:%s" % (int(rial), bucket)


class ApprovalLedger:
    """Persistent lock so one receipt is approved, and its SMS consumed, only once."""

    def __init__(self, work_dir):
        self.path = os.path.join(work_dir, "approved_keys.json")
        self._data = {}
        self._load()

    def _load(self):
        try:
            with open(self.path, encoding="utf-8") as f:
                raw = json.load(f)
            if isinstance(raw, dict):
                self._data = {
                    k: v for k, v in raw.items()
                    if isinstance(v, dict) and v.get("status") == "done"
                }
        except Exception:
            self._data = {}

    def _save(self):
        try:
            done = {k: v for k, v in self._data.items() if v.get("status") == "done"}
            pending = {k: v for k, v in self._data.items() if v.get("status") == "pending"}
            dr.atomic_write_json(self.path, {**done, **pending})
        except Exception:
            pass

    def status(self, key):
        row = self._data.get(key) or {}
        return row.get("status")

    def begin(self, key, side):
        row = self._data.get(key)
        if row and row.get("status") in ("pending", "done"):
            return False
        self._data[key] = {"status": "pending", "side": side}
        self._save()
        return True

    def finish(self, key):
        row = self._data.get(key)
        if not row:
            return
        row["status"] = "done"
        self._save()

    def release(self, key):
        row = self._data.get(key)
        if row and row.get("status") == "pending":
            self._data.pop(key, None)
            self._save()


def iter_inline_buttons(obj):
    """Yield (label, callback_data) from a Bale message payload."""
    if isinstance(obj, dict):
        text = obj.get("text")
        cb = obj.get("callback_data", obj.get("callbackData"))
        if isinstance(text, str) and cb is not None:
            data = cb.get("value") if isinstance(cb, dict) else cb
            if isinstance(data, str) and data:
                yield text, data
        for value in obj.values():
            yield from iter_inline_buttons(value)
    elif isinstance(obj, list):
        for value in obj:
            yield from iter_inline_buttons(value)


def bale_visible_text(message):
    parts = []
    content = getattr(message, "content", None) or getattr(message, "text", None) or ""
    if content:
        parts.append(str(content))
    raw = getattr(message, "raw", None) or {}

    def walk(obj):
        if isinstance(obj, dict):
            text = obj.get("text")
            if isinstance(text, str) and len(text) > 40:
                parts.append(text)
            for value in obj.values():
                walk(value)
        elif isinstance(obj, list):
            for value in obj:
                walk(value)

    walk(raw)
    unique = []
    for part in parts:
        if part not in unique:
            unique.append(part)
    return "\n".join(unique)


def bale_has_file(message):
    raw = getattr(message, "raw", None) or {}
    found = {"ok": False}

    def walk(obj):
        if found["ok"]:
            return
        if isinstance(obj, dict):
            if "document_message" in obj or "documentMessage" in obj:
                found["ok"] = True
                return
            for value in obj.values():
                walk(value)
        elif isinstance(obj, list):
            for value in obj:
                walk(value)

    walk(raw)
    return found["ok"]


def start_gateway_loop(activity, work_dir, api_id, api_hash, config_json):
    """
    Telegram: Telethon user session of the admin.
    Bale: balenova user session of the admin (phone OTP), not the bot API.
    One shop links both bots and shares cards. A tracking code is approved once.
    """
    global _gw_loop, _gw_client, _bale_user, _stop_requested, _wake_event
    _stop_requested = False
    cfg = json.loads(config_json)
    channels = cfg.get("channels") or {}
    tg_cfg = channels.get("telegram") or {}
    bale_cfg = channels.get("bale") or {}
    tg_enabled = bool(tg_cfg.get("enabled", True))
    bale_enabled = bool(bale_cfg.get("enabled", False))
    rule_cfg = cfg.get("rules") or {}
    triggers = active_triggers(rule_cfg.get("triggers"))
    approve_label = (rule_cfg.get("approve_label") or DEFAULT_APPROVE_LABEL).strip() or DEFAULT_APPROVE_LABEL
    app_version = str(cfg.get("app_version") or "")
    vp1_per_day = int(cfg.get("vp1_per_day") or dr.VP1_MAX_PER_DAY)

    aid, ahash = _resolve_credentials(api_id, api_hash)
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    session_path = os.path.join(work_dir, "virapay_session")
    # Open Telegram only when a kiosk shop actually uses it. A vitrin-only
    # gateway must not sit in a Telegram error just because the toggle is on.
    client = None
    _gw_loop, _gw_client = loop, None
    _load_used(work_dir)
    ledger = ApprovalLedger(work_dir)

    shops = []
    tg_index = {}
    registry = {}
    for b in cfg.get("bots", []):
        cards = []
        for c in b.get("cards", []):
            number = (c.get("number") or "").strip()
            sender = (c.get("sender") or "").strip()
            if number and sender:
                key = card_key(c)
                if key in registry:
                    if registry[key] not in cards:
                        cards.append(registry[key])
                    continue
                raw_account = c.get("account_number")
                if raw_account is None or str(raw_account).strip() == "":
                    raw_account = c.get("account_last4") or ""
                raw_account = str(raw_account).strip()
                acc_digits = re.sub(r"\D", "", _normalize(raw_account))
                item = {
                    "key": key,
                    "number": number,
                    "account_number": raw_account,
                    "account_last4": acc_digits[-4:] if len(acc_digits) >= 4 else "",
                    "sender": sender,
                    "bank_override": (c.get("bank_override") or "").strip(),
                    "rule": build_rule(c.get("sample", "")),
                }
                registry[key] = item
                cards.append(item)
        kind = (b.get("kind") or "kiosk").strip().lower()
        if kind not in ("kiosk", "vitrin"):
            kind = "kiosk"
        tg_name = (b.get("username") or "").strip().lstrip("@").lower()
        bale_name = (b.get("bale_username") or "").strip().lstrip("@").lower()
        api_url = safe_vitrin_url(b.get("api_url") or "")
        api_token = (b.get("api_token") or "").strip()
        dest = dr.clean_destination(b.get("dest"))
        if dest and dest["kind"] != ("wc" if kind == "vitrin" else "bot"):
            activity.appendLog("⚠️ %s: نوع مقصد QR با نوع فروشگاه نمی‌خواند؛ تأیید خودکار برای آن خاموش ماند" % (b.get("name") or b.get("id")))
            dest = None
        if dest and kind == "vitrin":
            # A site destination posts to the same /hook with the shop's own token.
            dest["api"] = api_url or ""
            dest["token"] = api_token
        if dest and kind == "kiosk" and not (safe_vitrin_url(dest.get("api")) and len(dest.get("token") or "") >= 16):
            # A bot destination is only usable after a signed `ping` (§3.3), so it needs api + token.
            activity.appendLog("⚠️ %s: آدرس API یا توکن مقصد ربات ثبت نشده؛ مثل قبل دکمهٔ تأیید زده می‌شود" % (b.get("name") or b.get("id")))
            dest = None
        if kind == "vitrin":
            sender = (b.get("sms_sender") or "").strip()
            if sender and not any((c.get("sender") or "").strip() == sender for c in cards):
                cards.append({
                    "key": "legacy:%s" % b.get("id"),
                    "number": "",
                    "sender": sender,
                    "rule": build_rule(b.get("sms_sample") or ""),
                })
            if not cards or not api_url or not api_token:
                continue
        elif not cards or not (tg_name or bale_name or dest):
            continue
        label_bits = []
        if tg_name:
            label_bits.append("@" + tg_name)
        if bale_name:
            label_bits.append("بله @" + bale_name)
        custom_phrase = (b.get("detection_phrase") or "").strip()
        custom_btn = (b.get("confirm_button") or "").strip()
        shop_name = (b.get("name") or "").strip()
        shop_triggers = [custom_phrase] if custom_phrase else triggers
        shop_approve = custom_btn if custom_btn else approve_label
        if shop_name and label_bits:
            display_label = "«%s» (%s)" % (shop_name, " / ".join(label_bits))
        elif shop_name:
            display_label = "«%s»" % shop_name
        else:
            display_label = " / ".join(label_bits) or str(b.get("id"))
        if kind == "vitrin":
            display_label = "ویترین " + display_label
        shop = {
            "id": b.get("id"),
            "name": shop_name,
            "tg": tg_name,
            "tg_id": str(b.get("bot_id") or ""),
            "bale": bale_name,
            "bale_id": str(b.get("bale_bot_id") or ""),
            "admin": (b.get("admin") or "").lstrip("@"),
            "prefer": (b.get("prefer") or "first").lower(),
            "cards": cards,
            "label": display_label,
            "detection_phrase": custom_phrase,
            "confirm_button": custom_btn,
            "triggers": shop_triggers,
            "approve_label": shop_approve,
            "kind": kind,
            "api_url": api_url or "",
            "api_token": api_token,
            "dest": dest,
        }
        shops.append(shop)
        if tg_name:
            tg_index[tg_name] = shop

    shops_by_id = {s["id"]: s for s in shops}
    links = {}
    sender_cards = {}
    for s in shops:
        for card in s["cards"]:
            key = card.get("key") or card_key(card)
            links.setdefault(key, [])
            if s["id"] not in links[key]:
                links[key].append(s["id"])
            group = sender_cards.setdefault((card.get("sender") or "").strip().lower(), [])
            if not any(item is card for item in group):
                group.append(card)
    shared_done = set()
    shared_lock = asyncio.Lock()
    vitrin_tries = {}
    vitrin_pending = {}

    orders = {}

    # ---- automatic confirmation by deposit (SPEC §6): modes, hints, outbox
    outbox = dr.Outbox(work_dir)
    modes_path = os.path.join(work_dir, "dest_modes.json")
    try:
        with open(modes_path, encoding="utf-8") as f:
            dest_modes = json.load(f)
        if not isinstance(dest_modes, dict):
            dest_modes = {}
    except Exception:
        dest_modes = {}
    order_hints = {}

    def _save_modes():
        try:
            dr.atomic_write_json(modes_path, dest_modes)
        except Exception:
            pass

    def _mode_of(shop):
        dest = shop.get("dest")
        if not dest or not dest.get("enabled"):
            return "legacy"
        if shop["kind"] == "vitrin":
            return "deposit"
        row = dest_modes.get(shop["id"]) or {}
        if row.get("store") != dest["store"]:
            return "legacy"
        return row.get("mode") if row.get("mode") in ("deposit", "legacy") else "legacy"

    def _caps_of(shop):
        row = dest_modes.get(shop["id"]) or {}
        return row.get("capabilities") or []

    def _uses_pipeline(shop):
        dest = shop.get("dest")
        if not dest or not dest.get("enabled"):
            return False
        if shop["kind"] == "vitrin":
            return dest["deliver"] != "https"  # https-only sites stay on the unchanged _vitrin_sms loop
        return _mode_of(shop) == "deposit"

    def _open_for(shop):
        return [o for o in orders.values() if o["shop"]["id"] == shop["id"] and not o.get("done")]

    recent_photo = {}
    pending_payment = {}
    inflight = set()
    history = {}
    photo_cache = []
    unresolved_notice = {}
    tg_holder = {"client": None}

    def _touch(shop, text, side, prompt, rial, message_id=None, message_ts=None):
        key = notice_key(
            text, rial, message_id=message_id, shop_id=shop.get("id"), message_ts=message_ts)
        if not key:
            return None
        if ledger.status(key) == "done":
            activity.appendLog("ℹ️ %s: این درخواست قبلاً تأیید شده و دوباره زده نمی‌شود" % shop["label"])
            return None
        order = orders.get(key)
        if order is None or order.get("done"):
            order = {"key": key, "shop": shop, "rial": rial, "prompts": {}, "done": False, "photo": False}
            orders[key] = order
        if rial and not order.get("rial"):
            order["rial"] = rial
        if prompt is not None:
            order["prompts"][side] = prompt
        return order

    def _note_photo(shop, side):
        now = time.time()
        recent_photo[(shop["id"], side)] = now
        activity.appendLog("📸 %s: عکس رسید از %s آمد" % (shop["label"], side))
        pend = pending_payment.get((shop["id"], side))
        if not pend or now - pend["at"] > PHOTO_WINDOW_SEC:
            activity.appendLog("📸 عکس رسید ذخیره شد؛ اگر پیام پرداخت تا دو دقیقه دیگر بیاید به آن وصل می‌شود")
            return
        order = orders.get(pend["key"])
        if order is not None and not order.get("photo"):
            order["photo"] = True
            activity.appendLog("📸 عکس رسید کمی بعد از پیام پرداخت آمد و به %s وصل شد (تأیید همچنان با پیامک است)" % pend["key"])

    def _take_photo(shop, side):
        now = time.time()
        seen = recent_photo.get((shop["id"], side))
        if seen is None or now - seen > PHOTO_WINDOW_SEC:
            return False
        recent_photo.pop((shop["id"], side), None)
        return True

    async def _click_side(side, order):
        shop_btn = order["shop"].get("approve_label") or approve_label
        if side == "telegram":
            event = order["prompts"].get("telegram")
            if event is None:
                return False, "پیام تلگرام در حافظه نیست"
            return await _click_approve(event, shop_btn)
        message = order["prompts"].get("bale")
        if message is None:
            return False, "پیام بله در حافظه نیست"
        import bale_account
        return await bale_account.click_approve(message, shop_btn)

    async def _verify(shop, key, side):
        if not key or key in inflight:
            return
        inflight.add(key)
        try:
            await _verify_locked(shop, key, side)
        finally:
            inflight.discard(key)

    async def _verify_locked(shop, key, side):
        order = orders.get(key)
        if order is None or order.get("done") or ledger.status(key) == "done":
            return
        prefer = shop.get("prefer") or "first"
        if prefer in ("telegram", "bale") and prefer != side:
            await asyncio.sleep(3)
            if _stop_requested or ledger.status(key) == "done":
                activity.appendLog("ℹ️ %s: تأیید به سکوی ترجیحی سپرده شد" % shop["label"])
                return
        rial = order.get("rial")
        if not rial:
            activity.appendLog("⚠️ %s: مبلغ سفارش در پیام پیدا نشد" % shop["label"])
            return
        activity.appendLog("🔍 %s: بررسی پیامک %s ریال | %s" % (shop["label"], f"{rial:,}", key))
        last_reason = None
        for _attempt in range(6):
            if _stop_requested or order.get("done") or ledger.status(key) == "done":
                return
            matched = None
            review = None
            for card in shop["cards"]:
                skey = (card.get("sender") or "").strip().lower()
                for body, sms_id in match_bank_sms_all(activity, rial, card["sender"], card["rule"]):
                    pick, owners = route_sms(
                        extract_printed_groups(body),
                        sender_cards.get(skey) or [card],
                        links,
                    )
                    if shop["id"] not in owners:
                        continue
                    if len(owners) > 1:
                        action, winner = await _shared_or_send(
                            {"sms_id": sms_id, "rial": rial, "occurred_at": 0, "tracking": ""},
                            owners, pick, card.get("sender") or "",
                        )
                        if action in ("handled", "review", "retry"):
                            continue
                        if action != "single" or winner != shop["id"]:
                            continue
                    matched = (pick.get("card") or card, sms_id)
                    break
                if matched:
                    break
            if not matched and review:
                sms_id, owners, pick = review
                if sms_id not in shared_done:
                    shared_done.add(sms_id)
                    detail = SHARED_REVIEW_DETAIL % _owner_names(owners)
                    activity.appendLog(
                        f"🟡 {shop['label']!s}: واریز {f'{rial:,}'!s} ریال روی کارت مشترک ({_owner_names(owners)!s}) با چند سفارش باز یا فروشگاه سایتی جور است؛ دکمه زده نشد"
                    )
                    for sid in owners:
                        if sid in shops_by_id:
                            _stat(
                                shops_by_id[sid], ST_REVIEW, rial, sms_id,
                                (pick.get("card") or {}).get("number") or "",
                                (pick.get("card") or card).get("sender") or "",
                                detail,
                            )
                return
            if not matched:
                reason = diagnose_sms(activity, rial, shop["cards"])
                if reason != last_reason:
                    activity.appendLog("❌ پیامک جور نشد: %s" % reason)
                    last_reason = reason
                await asyncio.sleep(10)
                continue
            card, sms_id = matched
            activity.appendLog("✅ پیامک کارت ••••%s با مبلغ جور شد" % (card.get("number") or "")[-4:])
            if not ledger.begin(key, side):
                activity.appendLog("ℹ️ %s: این رسید فقط یک بار تأیید می‌شود؛ دکمهٔ دوم زده نشد" % shop["label"])
                return
            try:
                clicked, detail = await _click_side(side, order)
            except Exception as exc:
                ledger.release(key)
                activity.appendLog("❌ زدن دکمه در %s خطا داد: %s" % (side, exc))
                return
            if not clicked:
                ledger.release(key)
                shop_btn = shop.get("approve_label") or approve_label
                activity.appendLog("❌ دکمه «%s» پیدا نشد. دکمه‌های پیام: %s" % (shop_btn, detail))
                return
            consume_sms(work_dir, sms_id)
            ledger.finish(key)
            order["done"] = True
            activity.appendLog("🟢 دکمه «%s» در %s زده شد؛ پیامک مصرف شد" % (detail, side))
            activity.recordTransaction(shop_stats_key(shop), card.get("number") or "", int(rial), True)
            return
        activity.appendLog("⏳ %s: تا یک دقیقه پیامک منطبق نیامد؛ آخرین دلیل: %s" % (shop["label"], last_reason or "نامشخص"))

    def _push_history(shop, side, msg, text, is_photo):
        key = (shop["id"], side)
        rows = history.setdefault(key, [])
        mid = getattr(msg, "id", None)
        ts = message_timestamp(msg)
        if mid is not None:
            for row in rows:
                if row.get("id") == mid:
                    if text and not row.get("text"):
                        row["text"] = text
                    if is_photo:
                        row["photo"] = True
                    row["msg"] = msg
                    row["ts"] = ts
                    return
        rows.append({"id": mid, "ts": ts, "text": text or "", "msg": msg, "photo": bool(is_photo)})
        rows.sort(key=lambda row: row["ts"])
        cutoff = time.time() - (SMS_MAX_AGE_MS / 1000.0) - PHOTO_WINDOW_SEC
        history[key] = [row for row in rows if row["ts"] >= cutoff][-40:]

    async def _load_photo_bytes(msg):
        key = (getattr(msg, "chat_id", None), getattr(msg, "id", None))
        for cached_key, blob in photo_cache:
            if cached_key == key and blob:
                return blob, None
        download = getattr(msg, "download_media", None)
        if download is None:
            return None, "عکس رسید دانلود نشد"
        try:
            data = await wait_bounded(download(file=bytes), 20)
        except Exception as exc:
            return None, "عکس رسید دانلود نشد: %s" % exc_text(exc)
        if not isinstance(data, (bytes, bytearray)) or len(data) < 4000:
            return None, "عکس رسید خیلی کوچک یا خراب است و مبلغ خوانده نشد"
        data = bytes(data)
        photo_cache.append((key, data))
        del photo_cache[:-6]
        return data, None

    async def _ocr_image(data):
        fn = getattr(activity, "ocrReceipt", None)
        if fn is None:
            return None, "موتور خواندن رسید روی گوشی آماده نیست"
        try:
            text = await wait_bounded(asyncio.to_thread(fn, data), 40)
        except Exception as exc:
            return None, "خواندن عکس رسید خطا داد: %s" % exc_text(exc)
        if text is None:
            return None, "موتور خواندن رسید روی گوشی آماده نیست"
        text = str(text)
        if text.startswith("ENGINE:"):
            reason = text[7:].strip() or "موتور خواندن رسید روی گوشی آماده نیست"
            return None, reason
        return text, None

    async def _amount_from_photo(shop, side, prompt, text, forced_photo=None):
        ts = message_timestamp(prompt)
        mid = getattr(prompt, "id", None)
        rows = history.get((shop["id"], side), [])
        photo = forced_photo
        if photo is None and message_has_image(prompt):
            photo = prompt
        if photo is None:
            picked = pick_receipt_photo(rows, ts, PHOTO_WINDOW_SEC)
            photo = picked.get("msg") if picked else None
        if photo is None:
            return False, None, ""
        context = context_text_for(rows, ts, mid, PHOTO_WINDOW_SEC)
        if text:
            context = (context + "\n" + text).strip()
        data, err = await _load_photo_bytes(photo)
        if err:
            return True, None, err
        ocr_text, ocr_err = await _ocr_image(data)
        if ocr_err:
            return True, None, ocr_err
        rial, note = receipt_ocr.resolve_receipt_amount(ocr_text, context)
        if not rial:
            return True, None, note
        return True, rial, note

    async def _open_and_verify(shop, side, text, prompt, rial, photo):
        if shop["kind"] == "kiosk" and _mode_of(shop) == "deposit":
            # §6.2 deposit mode: virabot confirms by itself; never press the admin button here.
            code = extract_tracking_code(text) or ""
            hints = order_hints.setdefault(shop["id"], [])
            now_hint = time.time()
            hints[:] = [h for h in hints if now_hint - h["at"] < dr.HINT_SECONDS and h["id_order"] != code]
            hints.append({"rial": int(rial), "id_order": code, "at": now_hint})
            activity.appendLog("🤖 %s: تأیید خودکار سرور روشن است؛ دکمه زده نمی‌شود و واریز به سرور فرستاده می‌شود" % shop["label"])
            return
        order = _touch(
            shop, text, side, prompt, rial,
            message_id=getattr(prompt, "id", None),
            message_ts=message_timestamp(prompt),
        )
        if order is None:
            return
        order["photo"] = bool(order.get("photo") or photo)
        pending_payment[(shop["id"], side)] = {"key": order["key"], "at": time.time()}
        await _verify(shop, order["key"], side)

    async def _expire_unresolved(shop, side, token):
        await asyncio.sleep(PHOTO_WINDOW_SEC)
        if _stop_requested:
            return
        slot = (shop["id"], side)
        pend = unresolved_notice.get(slot)
        if not pend or pend.get("token") != token:
            return
        unresolved_notice.pop(slot, None)
        activity.appendLog("❌ %s: عکس رسید نیامد و مبلغ از روی عکس خوانده نشد" % shop["label"])

    async def _try_late_photo(shop, side, photo_msg):
        slot = (shop["id"], side)
        pend = unresolved_notice.get(slot)
        if not pend or time.time() - pend["at"] > PHOTO_WINDOW_SEC:
            return
        looked, rial, note = await _amount_from_photo(shop, side, pend["prompt"], pend["text"], photo_msg)
        if not rial:
            if looked and note:
                activity.appendLog("❌ %s" % note)
            unresolved_notice.pop(slot, None)
            return
        unresolved_notice.pop(slot, None)
        activity.appendLog("🧾 %s" % note)
        await _open_and_verify(shop, side, pend["text"], pend["prompt"], rial, True)

    async def _handle_shop_message(shop, side, text, prompt, is_media):
        shop_triggers = shop.get("triggers") or triggers
        payment = is_payment_notice(text, shop_triggers)
        if is_media and not payment:
            _note_photo(shop, side)
            await _try_late_photo(shop, side, prompt)
            return
        if not payment:
            if "پیگیری" in (text or "") or "مبلغ" in (text or ""):
                activity.appendLog("ℹ️ %s: پیام %s عبارت تشخیص پرداخت را نداشت" % (shop["label"], side))
            return
        ts = message_timestamp(prompt)
        if message_is_stale(ts):
            return
        shop_btn = shop.get("approve_label") or approve_label
        if not approve_button_pending(message_button_labels(prompt), shop_btn):
            activity.appendLog("ℹ️ %s: درخواست قبلاً تأیید شده یا دکمهٔ تأیید ندارد و دوباره زده نمی‌شود" % shop["label"])
            return
        early = notice_key(
            text, message_id=getattr(prompt, "id", None), shop_id=shop.get("id"), message_ts=ts)
        if early and (ledger.status(early) == "done" or early in inflight):
            return
        activity.appendLog("📩 %s: پیام پرداخت از %s دیده شد" % (shop["label"], side))
        rial = parse_paid_rial(text)
        if rial is not None:
            code = extract_tracking_code(text)
            if not code:
                activity.appendLog("⚠️ کد پیگیری پرداخت پیدا نشد؛ کلید جایگزین مبلغ+زمان است")
            activity.appendLog("🧾 مبلغ پرداختی: %s تومان (%s ریال) | کد پیگیری: %s" % (
                f"{rial // 10:,}", f"{rial:,}", code or "—"))
            photo = bool(is_media or _take_photo(shop, side))
            if photo:
                activity.appendLog("📸 عکس رسید همین چت به این پرداخت وصل شد (تأیید فقط با پیامک)")
            else:
                activity.appendLog("📸 عکس رسید هنوز نیامده؛ تأیید با پیامک انجام می‌شود و اگر کمی بعد بیاید وصل می‌شود")
            await _open_and_verify(shop, side, text, prompt, rial, photo)
            return
        looked, rial, note = await _amount_from_photo(shop, side, prompt, text)
        if rial:
            activity.appendLog("🧾 %s" % note)
            if not extract_tracking_code(text):
                activity.appendLog("⚠️ کد پیگیری در این پیام نیست؛ مبلغ از عکس رسید با پیامک سنجیده می‌شود")
            await _open_and_verify(shop, side, text, prompt, rial, True)
            return
        if looked:
            activity.appendLog("❌ %s" % (note or "مبلغ واریز در رسید پیدا نشد"))
            return
        token = uuid.uuid4().hex
        unresolved_notice[(shop["id"], side)] = {
            "ts": ts, "text": text, "prompt": prompt, "at": time.time(), "token": token,
        }
        activity.appendLog("📸 عکس رسید هنوز کنار این درخواست نیست؛ تا دو دقیقه برای خواندن مبلغ از عکس صبر می‌شود")
        asyncio.create_task(_expire_unresolved(shop, side, token))

    async def _on_telegram(event):
        if getattr(event, "out", False):
            return
        try:
            chat = await event.get_chat()
            sender = await event.get_sender()
            uname = getattr(chat, "username", None) or getattr(sender, "username", None) or ""
            sender_id = getattr(event, "sender_id", None) or getattr(sender, "id", None)
        except Exception as exc:
            activity.appendLog("⚠️ telegram: %s" % exc_text(exc))
            return
        text = event.raw_text or ""
        shop = shop_for_telegram(tg_index, shops, uname, sender_id)
        if shop is None:
            if is_payment_notice(text, triggers):
                activity.appendLog("⚠️ پیام پرداخت تلگرام از @%s بود ولی این یوزرنیم در فروشگاه‌ها نیست" % (uname or "?"))
            return
        if shop["tg_id"] and sender_id and str(sender_id) != str(shop["tg_id"]):
            activity.appendLog("⚠️ پیام تلگرام از آیدی %s بود نه ربات فروشگاه %s" % (sender_id, shop["tg_id"]))
            return
        photo = message_has_image(event)
        _push_history(shop, "telegram", event, text, photo)
        await _handle_shop_message(shop, "telegram", text, event, photo)

    def _make_gateway_client():
        # auto_reconnect is off: a dead socket must return to this loop, which
        # marks the channel disconnected and opens a new session itself.
        created = TelegramClient(
            session_path, aid, ahash, loop=loop,
            auto_reconnect=False,
            sequential_updates=False,
        )
        created.add_event_handler(_on_telegram, events.NewMessage())
        return created

    need_tg = tg_enabled and any(s["kind"] == "kiosk" and s["tg"] for s in shops)
    need_bale = bale_enabled and any(s["kind"] == "kiosk" and s["bale"] for s in shops)
    has_vitrin = any(s["kind"] == "vitrin" for s in shops)
    has_bot_dest = any(s["kind"] == "kiosk" and s.get("dest") for s in shops)
    if need_tg:
        client = _make_gateway_client()
        tg_holder["client"] = client
        _gw_client = client

    async def _sleep_chunk(seconds):
        left = float(seconds)
        while left > 0 and not _stop_requested:
            step = min(1.0, left)
            await asyncio.sleep(step)
            left -= step

    async def _shop_entity(current, shop):
        try:
            return await wait_bounded(current.get_entity(shop["tg"]), 20)
        except Exception:
            raw_id = str(shop.get("tg_id") or "").strip()
            if raw_id.lstrip("-").isdigit():
                return await wait_bounded(current.get_entity(int(raw_id)), 20)
            raise

    async def _scan_recent_pending(side, client_or_none, shops_list):
        """Recent unpaid notices only. Runs beside live messages, not in front of them."""
        current = tg_holder.get("client")
        if side != "telegram" or current is None:
            return
        activity.appendLog("🔍 بررسی پیام‌های اخیر تلگرام برای درخواست‌های در انتظار...")
        for shop in shops_list:
            if _stop_requested:
                return
            if shop.get("kind") != "kiosk" or not shop.get("tg"):
                continue
            stale = 0
            try:
                entity = await _shop_entity(current, shop)
                batch = []
                async for msg in current.iter_messages(entity, limit=30):
                    if _stop_requested:
                        return
                    batch.append(msg)
                batch.reverse()
                for msg in batch:
                    if _stop_requested:
                        return
                    text = msg.raw_text or ""
                    photo = message_has_image(msg)
                    _push_history(shop, "telegram", msg, text, photo)
                    reason = scan_skip_reason(
                        text,
                        shop.get("triggers") or triggers,
                        message_button_labels(msg),
                        shop.get("approve_label") or approve_label,
                        message_timestamp(msg),
                    )
                    if reason == "stale":
                        stale += 1
                        continue
                    if reason == "confirmed":
                        activity.appendLog(
                            "ℹ️ %s: درخواست قبلاً تأیید شده یا دکمهٔ تأیید ندارد و دوباره بررسی نمی‌شود"
                            % shop["label"])
                        continue
                    if reason:
                        continue
                    await _handle_shop_message(shop, "telegram", text, msg, photo)
            except Exception as exc:
                activity.appendLog("⚠️ اسکن اخیر تلگرام %s: %s" % (shop.get("label"), exc_text(exc)))
            if stale:
                activity.appendLog("ℹ️ %s: %d درخواست قدیمی‌تر از ۳۰ دقیقه رد شد" % (shop["label"], stale))
        activity.appendLog("✅ اسکن پیام‌های اخیر تلگرام تمام شد")

    async def _telegram_main():
        global _gw_client
        if tg_holder.get("client") is None:
            _set_channel(activity, "telegram", "disabled")
            return
        announced = False
        while not _stop_requested:
            current = tg_holder.get("client")
            if current is None:
                return
            _tg_state["v"] = "connecting"
            _set_channel(activity, "telegram", "connecting")
            waiter = None
            scan_task = None
            try:
                if not current.is_connected():
                    await wait_bounded(current.connect(), 40)
                if not await wait_bounded(current.is_user_authorized(), 20):
                    _tg_state["v"] = "error"
                    _set_channel(activity, "telegram", "error")
                    activity.appendLog("❌ نشست تلگرام معتبر نیست. سه دقیقهٔ دیگر دوباره بررسی می‌شود.")
                    await _sleep_chunk(health_interval_seconds())
                    continue
                me = await wait_bounded(current.get_me(), 20)
                my_name = (getattr(me, "username", None) or "").lower()
                if not announced:
                    for shop in shops:
                        if shop["kind"] != "kiosk":
                            continue
                        if shop["admin"] and my_name and shop["admin"].lower() != my_name:
                            activity.appendLog("⚠️ %s: ادمین تلگرام @%s با اکانت واردشده (@%s) یکی نیست" % (
                                shop["label"], shop["admin"], my_name))
                    announced = True
                _tg_state["v"] = "connected"
                _set_channel(activity, "telegram", "connected")
                activity.appendLog("🟢 تلگرام متصل شد / Telegram connected")
                scan_task = asyncio.create_task(_scan_recent_pending("telegram", current, shops))
                waiter = asyncio.create_task(current.run_until_disconnected())
                waited = 0
                while not _stop_requested and not waiter.done():
                    await asyncio.sleep(1)
                    waited += 1
                    if _stop_requested or waiter.done():
                        break
                    if waited < health_interval_seconds():
                        continue
                    waited = 0
                    try:
                        await wait_bounded(current.get_me(), 20)
                    except Exception as exc:
                        activity.appendLog("⚠️ تلگرام پاسخ نداد؛ اتصال از نو ساخته می‌شود: %s" % exc_text(exc))
                        _tg_state["v"] = "error"
                        _set_channel(activity, "telegram", "error")
                        break
            except Exception as exc:
                _tg_state["v"] = "error"
                _set_channel(activity, "telegram", "error")
                activity.appendLog("⚠️ تلگرام در دسترس نیست و بله مسدود نشد: %s" % exc_text(exc))
            if _stop_requested:
                await abandon_telegram(current, waiter, scan_task)
                return
            wedged = not await abandon_telegram(current, waiter, scan_task)
            if _stop_requested:
                return
            if wedged:
                activity.appendLog("⚠️ نشست تلگرام گیر کرده بود و از نو ساخته شد")
                try:
                    current.remove_event_handler(_on_telegram)
                except Exception:
                    pass
                release_session(current)
                fresh = _make_gateway_client()
                tg_holder["client"] = fresh
                _gw_client = fresh
            _tg_state["v"] = "error"
            _set_channel(activity, "telegram", "error")
            activity.appendLog("🔁 تلگرام قطع شد. سه دقیقهٔ دیگر دوباره وصل می‌شود.")
            await _sleep_chunk(health_interval_seconds())

    async def _on_bale(event):
        message = event.message
        if getattr(message, "is_outgoing", False):
            return
        author = getattr(message, "author", None)
        chat = getattr(message, "chat", None)
        uname = (getattr(author, "username", None) or getattr(chat, "username", None) or "").lower().lstrip("@")
        sender_id = str(getattr(author, "id", "") or "")
        shop = None
        for item in shops:
            if item["bale"] and uname == item["bale"]:
                shop = item
                break
            if item["bale_id"] and sender_id == item["bale_id"]:
                shop = item
                break
        text = bale_visible_text(message)
        if shop is None:
            if is_payment_notice(text, triggers):
                activity.appendLog("⚠️ پیام پرداخت بله از @%s (آیدی %s) بود ولی این ربات در فروشگاه‌ها نیست" % (uname or "?", sender_id))
            return
        await _handle_shop_message(shop, "bale", text, message, bale_has_file(message))

    async def _bale_main():
        global _bale_user
        if not bale_enabled:
            _set_channel(activity, "bale", "disabled")
            return
        import bale_account
        try:
            from bale.events import NewMessage as BaleNewMessage
        except Exception as exc:
            _set_channel(activity, "bale", "error")
            activity.appendLog("❌ کتابخانه کاربر بله بار نشد: %s" % exc)
            return
        warned_session = False
        while not _stop_requested:
            if not bale_account.has_session(work_dir):
                _bale_state["v"] = "unconfigured"
                _set_channel(activity, "bale", "unconfigured")
                if not warned_session:
                    activity.appendLog("⚠️ اکانت ادمین بله وارد نشده است. سه دقیقهٔ دیگر دوباره بررسی می‌شود.")
                    warned_session = True
                await _sleep_chunk(health_interval_seconds())
                continue
            warned_session = False
            user_client = bale_account._client(work_dir)
            _bale_user = user_client
            user_client.on(BaleNewMessage)(_on_bale)

            async def _on_connect(connected, *_args):
                _bale_state["v"] = "connected"
                _set_channel(activity, "bale", "connected")
                user = getattr(connected, "user", None)
                name = getattr(user, "username", None) or getattr(user, "name", None) or ""
                activity.appendLog("🟢 بله متصل شد: %s" % (name or "ادمین"))

            user_client.on_connect(_on_connect)
            _bale_state["v"] = "connecting"
            _set_channel(activity, "bale", "connecting")
            runner = asyncio.create_task(user_client.run())
            waited = 0
            try:
                while not _stop_requested and not runner.done():
                    await asyncio.sleep(1)
                    waited += 1
                    if _stop_requested or runner.done():
                        break
                    if waited < health_interval_seconds():
                        continue
                    waited = 0
                    try:
                        await asyncio.wait_for(user_client.get_me(), timeout=20)
                    except Exception as exc:
                        activity.appendLog("⚠️ بله پاسخ نداد؛ اتصال از نو ساخته می‌شود: %s" % exc)
                        try:
                            await user_client.stop()
                        except Exception:
                            pass
                        break
                if not runner.done():
                    try:
                        await user_client.stop()
                    except Exception:
                        pass
                    runner.cancel()
                try:
                    await runner
                except Exception:
                    pass
            finally:
                if _bale_user is user_client:
                    _bale_user = None
            if _stop_requested:
                return
            _bale_state["v"] = "error"
            _set_channel(activity, "bale", "error")
            activity.appendLog("🔁 بله قطع شد. سه دقیقهٔ دیگر دوباره وصل می‌شود.")
            await _sleep_chunk(health_interval_seconds())

    def _card_last4(number):
        digits = "".join(ch for ch in (number or "") if ch.isdigit())
        return digits[-4:] if len(digits) >= 4 else ""

    _stat_failed = []

    def _stat(shop, status, rial, sms_id, card="", bank="", detail=""):
        """One transaction row per SMS id: created on the first result, updated on every later one."""
        try:
            activity.recordTransactionStatus(
                shop_stats_key(shop), card or "", int(rial), str(sms_id or ""), status,
                "ویترین" if shop.get("kind") == "vitrin" else "ربات", bank or "", "", detail or "",
            )
        except Exception as exc:
            if not _stat_failed:
                _stat_failed.append(1)
                activity.appendLog("⚠️ ثبت آمار تراکنش ناموفق بود: %s" % exc)

    def _by_sender(shop):
        groups = {}
        for card in shop["cards"]:
            groups.setdefault((card.get("sender") or "").strip().lower(), []).append(card)
        return groups

    def _owner_names(owner_ids):
        return "، ".join(
            shops_by_id[sid].get("name") or shops_by_id[sid]["label"]
            for sid in owner_ids if sid in shops_by_id
        )

    def _shared_review(dep, owner_ids, pick, sender_name):
        """A shared card's SMS that cannot be given to exactly one shop: consume once, mark review everywhere."""
        sms_id = dep.get("sms_id")
        rial = int(dep.get("rial") or 0)
        consume_sms(work_dir, sms_id)
        if sms_id in shared_done:
            return
        shared_done.add(sms_id)
        card = pick.get("card") or {}
        stat_card = card.get("number") or pick.get("card_last4") or pick.get("dest_last4") or ""
        detail = SHARED_REVIEW_DETAIL % _owner_names(owner_ids)
        activity.appendLog(
            f"🟡 واریز {f'{rial:,}'!s} ریال روی کارت مشترک ({_owner_names(owner_ids)!s}) خودکار تأیید نشد؛ برای جلوگیری از تأیید دوباره در بررسی ماند"
        )
        for sid in owner_ids:
            if sid in shops_by_id:
                _stat(shops_by_id[sid], ST_REVIEW, rial, sms_id, stat_card, sender_name, detail)

    def _route(shop, dep, sender_key, cards_same):
        """(pick, owners). Falls back to this shop's own cards of the sender."""
        pool = sender_cards.get(sender_key) or cards_same
        return route_sms(dep.get("printed") or dep.get("card_last4s"), pool, links)

    def _click_ids(owner_ids):
        return [
            sid for sid in owner_ids
            if sid in shops_by_id and shops_by_id[sid]["kind"] == "kiosk" and not _uses_pipeline(shops_by_id[sid])
        ]

    def _pending_ids(owner_ids, rial):
        return [
            sid for sid in owner_ids
            if sid in shops_by_id and any(int(o.get("rial") or 0) == int(rial) for o in _open_for(shops_by_id[sid]))
        ]

    async def _ask_vitrins(vitrin_shops, dep, pick, sender_name):
        payload = inquiry_payload(
            "",
            dep.get("rial") or 0,
            dep.get("sms_id"),
            sender_name,
            pick.get("card_last4") or "",
            dep.get("occurred_at") or dep.get("ts") or 0,
            dep.get("tracking") or "",
            pick.get("sms_card_last4") or "",
            pick.get("payer_last4") or "",
            pick.get("sms_account_last4") or "",
        )

        async def one(site):
            payload_for_site = dict(payload)
            payload_for_site["store"] = site.get("name") or ""
            status, body, error = await asyncio.to_thread(
                post_signed_json_body,
                inquiry_url(site.get("api_url") or ""),
                site.get("api_token") or "",
                payload_for_site,
                10,
            )
            return site["id"], classify_inquiry(status, body, error)

        pairs = await asyncio.gather(*(one(site) for site in vitrin_shops))
        return dict(pairs)

    async def _post_vitrin(shop, dep, pick, sender_name):
        """Existing payment webhook. Unchanged body. Retries and the 30-minute expiry use the same maps as a single-shop send."""
        rial = dep.get("rial")
        sms_id = dep.get("sms_id")
        payload = vitrin_payment_payload(
            shop.get("name") or "",
            rial,
            sms_id,
            sender_name,
            pick.get("card_last4") or "",
            dep.get("occurred_at") or dep.get("ts") or 0,
            dep.get("tracking") or "",
            pick.get("sms_card_last4") or "",
            pick.get("payer_last4") or "",
            pick.get("sms_account_last4") or "",
        )
        status, resp, error = await asyncio.to_thread(
            post_signed_json_body, shop.get("api_url") or "", shop.get("api_token") or "", payload,
        )
        tkey = (shop["id"], sms_id)
        n = vitrin_tries.get(tkey, 0) + 1
        action, st, detail = vitrin_outcome(status, resp, error, n)
        stat_card = (pick.get("card") or {}).get("number") or pick.get("card_last4") or pick.get("dest_last4") or ""
        if action in ("done", "poison"):
            consume_sms(work_dir, sms_id)
            vitrin_tries.pop(tkey, None)
            vitrin_pending.pop(tkey, None)
            if action == "poison":
                activity.appendLog("⚠️ %s: سایت واریز %s ریال را سه بار نپذیرفت؛ کنار گذاشته شد" % (shop["label"], f"{int(rial):,}"))
            elif st == ST_CONFIRMED:
                activity.appendLog("✅ %s: واریز %s ریال به سایت رسید و سفارش تأیید شد" % (shop["label"], f"{int(rial):,}"))
            elif st == ST_NO_MATCH:
                activity.appendLog("ℹ️ %s: واریز %s ریال به سایت رسید ولی سفارش منطبقی نبود؛ سایت آن را نگه داشت" % (shop["label"], f"{int(rial):,}"))
            elif st == ST_REVIEW:
                activity.appendLog("🟡 %s: واریز %s ریال به سایت رسید و برای بررسی دستی ثبت شد" % (shop["label"], f"{int(rial):,}"))
            else:
                activity.appendLog("🟢 %s: واریز %s ریال به سایت ارسال شد" % (shop["label"], f"{int(rial):,}"))
            _stat(shop, st if action == "done" else ST_FAILED, rial, sms_id, stat_card, sender_name, detail)
            return True
        vitrin_tries[tkey] = n
        row = vitrin_pending.setdefault(tkey, {
            "rial": int(rial or 0), "card": stat_card, "bank": sender_name,
            "at": int(dep.get("occurred_at") or dep.get("ts") or 0) or int(time.time()),
        })
        row["next"] = time.time() + VITRIN_SMS_SECONDS
        if action == "auth":
            activity.appendLog("❌ %s: %s (تلاش %d)؛ پیامک مصرف نشد. این خطای فیلترشکن نیست." % (shop["label"], detail, n))
        elif detail == "سایت مشغول بود":
            activity.appendLog("⏳ %s: سایت مشغول بود (تلاش %d)؛ پیامک نگه داشته شد تا دوباره ارسال شود." % (shop["label"], n))
        else:
            activity.appendLog("⚠️ %s: سایت جواب نداد (تلاش %d)؛ پیامک نگه داشته شد تا دوباره ارسال شود." % (shop["label"], n))
        _stat(shop, ST_FAILED, rial, sms_id, stat_card, sender_name, "%s (تلاش %d)" % (detail, n))
        return False

    async def _shared_or_send(dep, owners, pick, sender_name):
        """('handled', None) when sent or recorded, else ('single', shop_id) or ('review', None)."""
        sms_id = dep.get("sms_id")
        async with shared_lock:
            if sms_id in _used_sms_ids:
                return ("handled", None)
            waiting = [info for (sid, mid), info in vitrin_pending.items() if mid == sms_id]
            if waiting and min(info.get("next") or 0 for info in waiting) > time.time():
                return ("retry", None)
            if sms_id in shared_done:
                return ("handled", None)
            vitrins = [shops_by_id[sid] for sid in owners if sid in shops_by_id and shops_by_id[sid]["kind"] == "vitrin"]
            local = _click_ids(owners)
            if vitrins:
                answers = await _ask_vitrins(vitrins, dep, pick, sender_name)
                if sms_id in shared_done or sms_id in _used_sms_ids:
                    return ("handled", None)
                # Open bot orders can arrive while the sites are answering. Read them after the inquiry.
                pending = _pending_ids(owners, dep.get("rial") or 0)
                action, winner = resolve_shared_inquiry(
                    owners, [site["id"] for site in vitrins], answers, local, pending,
                )
            else:
                pending = _pending_ids(owners, dep.get("rial") or 0)
                action, winner = shared_decision(owners, local, pending)
            if action == "retry":
                _note_inquiry_wait(dep, owners, sender_name, pick)
                return ("retry", None)
            _drop_inquiry_wait(sms_id)
            if action == "review":
                _shared_review(dep, owners, pick, sender_name)
                return ("review", None)
            if action != "send":
                return (action, winner)
            if _pending_ids(owners, dep.get("rial") or 0):
                _shared_review(dep, owners, pick, sender_name)
                return ("review", None)
            site = shops_by_id.get(winner)
            shared_done.add(sms_id)
        if site is None:
            shared_done.discard(sms_id)
            _shared_review(dep, owners, pick, sender_name)
            return ("review", None)
        if _pending_ids(owners, dep.get("rial") or 0):
            shared_done.discard(sms_id)
            _shared_review(dep, owners, pick, sender_name)
            return ("review", None)
        sent = await _post_vitrin(site, dep, pick, sender_name)
        if not sent:
            shared_done.discard(sms_id)
            return ("retry", None)
        return ("handled", None)

    def _drop_inquiry_wait(sms_id):
        vitrin_pending.pop(("inquiry", sms_id), None)

    def _note_inquiry_wait(dep, owners, sender_name, pick):
        """Remember a transient inquiry so the next pass waits, and the 30-minute sweep can review it."""
        sms_id = dep.get("sms_id")
        now = time.time()
        row = vitrin_pending.setdefault(("inquiry", sms_id), {
            "kind": "inquiry",
            "at": int(dep.get("occurred_at") or dep.get("ts") or 0) or int(now),
            "rial": int(dep.get("rial") or 0),
            "card": (pick.get("card") or {}).get("number") or pick.get("card_last4") or "",
            "bank": sender_name or "",
            "owners": list(owners),
        })
        row["next"] = now + VITRIN_SMS_SECONDS
        row["owners"] = list(owners)

    def _expire_vitrin_pending():
        """Drop a vitrin send that is still failing after 30 minutes, including a pipeline (VP1) shop."""
        now = time.time()
        for tkey, info in list(vitrin_pending.items()):
            if now - info["at"] <= dr.MAX_AGE_SECONDS:
                continue
            vitrin_pending.pop(tkey, None)
            vitrin_tries.pop(tkey, None)
            consume_sms(work_dir, tkey[1])
            if info.get("kind") == "inquiry":
                activity.appendLog("🟡 واریز %s ریال بعد از استعلام ناموفق در بررسی ماند" % f"{info['rial']:,}")
                for sid in info.get("owners") or []:
                    shop = shops_by_id.get(sid)
                    if shop:
                        _stat(shop, ST_REVIEW, info["rial"], tkey[1], info.get("card") or "", info.get("bank") or "", "استعلام سایت تا ۳۰ دقیقه جواب قطعی نداد")
                continue
            shop = shops_by_id.get(tkey[0])
            label = shop["label"] if shop else tkey[0]
            activity.appendLog("⌛ %s: واریز %s ریال تا ۳۰ دقیقه به سایت نرسید و دیگر ارسال نمی‌شود" % (label, f"{info['rial']:,}"))
            if shop:
                _stat(shop, ST_EXPIRED, info["rial"], tkey[1], info.get("card") or "", info.get("bank") or "", "پیامک بیش از ۳۰ دقیقه مانده بود")

    async def _vitrin_sms():
        """Push a matched deposit as soon as the SMS arrives. Do not wait 3 minutes."""
        tries = vitrin_tries
        pending = vitrin_pending  # (shop id, sms id) -> what to show if the SMS gets too old before delivery
        while not _stop_requested:
            _expire_vitrin_pending()
            for shop in shops:
                if shop.get("kind") != "vitrin" or _stop_requested or _uses_pipeline(shop):
                    continue
                # Cards of one bank share the SMS sender: read each SMS once per sender, then pick the card by digits.
                for _sender_key, cards_same in _by_sender(shop).items():
                    seen = set()
                    deposits = []
                    for card in cards_same:
                        for dep in fresh_deposits(activity, card.get("sender"), card.get("rule")):
                            if dep.get("sms_id") not in seen:
                                seen.add(dep.get("sms_id"))
                                deposits.append(dep)
                    for dep in deposits:
                        if _stop_requested:
                            return
                        sms_id = dep.get("sms_id")
                        if sms_id in _used_sms_ids:
                            continue
                        rial = dep.get("rial")
                        sender_name = cards_same[0].get("sender") or ""
                        pick, owners = _route(shop, dep, _sender_key, cards_same)
                        if shop["id"] not in owners:
                            continue
                        if len(owners) > 1:
                            action, _winner = await _shared_or_send(dep, owners, pick, sender_name)
                            if action in ("handled", "review", "retry"):
                                continue
                            _shared_review(dep, owners, pick, sender_name)
                            continue
                        card = pick["card"] or {}
                        stat_card = card.get("number") or pick["card_last4"] or pick["dest_last4"]
                        payload = vitrin_payment_payload(
                            shop.get("name") or "",
                            rial,
                            sms_id,
                            sender_name,
                            pick["card_last4"],
                            dep.get("occurred_at") or 0,
                            dep.get("tracking") or "",
                            pick["sms_card_last4"],
                            pick["payer_last4"],
                            pick["sms_account_last4"],
                        )
                        status, resp, error = await asyncio.to_thread(
                            post_signed_json_body,
                            shop.get("api_url") or "",
                            shop.get("api_token") or "",
                            payload,
                        )
                        tkey = (shop["id"], sms_id)
                        n = tries.get(tkey, 0) + 1
                        action, st, detail = vitrin_outcome(status, resp, error, n)
                        if action in ("done", "poison"):
                            consume_sms(work_dir, sms_id)
                            tries.pop(tkey, None)
                            pending.pop(tkey, None)
                            if action == "poison":
                                activity.appendLog("⚠️ %s: سایت واریز %s ریال را سه بار نپذیرفت؛ کنار گذاشته شد" % (shop["label"], f"{int(rial):,}"))
                            elif st == ST_CONFIRMED:
                                activity.appendLog("✅ %s: واریز %s ریال به سایت رسید و سفارش تأیید شد" % (shop["label"], f"{int(rial):,}"))
                            elif st == ST_NO_MATCH:
                                activity.appendLog("ℹ️ %s: واریز %s ریال به سایت رسید ولی سفارش منطبقی نبود؛ سایت آن را نگه داشت" % (shop["label"], f"{int(rial):,}"))
                            elif st == ST_REVIEW:
                                activity.appendLog("🟡 %s: واریز %s ریال به سایت رسید و برای بررسی دستی ثبت شد" % (shop["label"], f"{int(rial):,}"))
                            else:
                                activity.appendLog("🟢 %s: واریز %s ریال به سایت ارسال شد" % (shop["label"], f"{int(rial):,}"))
                            _stat(shop, st, rial, sms_id, stat_card, sender_name, detail)
                            continue
                        tries[tkey] = n
                        pending.setdefault(tkey, {
                            "rial": int(rial), "card": stat_card, "bank": sender_name,
                            "at": int(dep.get("occurred_at") or 0) or int(time.time()),
                        })
                        if action == "auth":
                            activity.appendLog("❌ %s: %s (تلاش %d)؛ پیامک مصرف نشد. این خطای فیلترشکن نیست." % (shop["label"], detail, n))
                        elif detail == "سایت مشغول بود":
                            activity.appendLog("⏳ %s: سایت مشغول بود (تلاش %d)؛ پیامک نگه داشته شد تا دوباره ارسال شود." % (shop["label"], n))
                        else:
                            activity.appendLog("⚠️ %s: سایت جواب نداد (تلاش %d)؛ پیامک نگه داشته شد تا دوباره ارسال شود." % (shop["label"], n))
                        _stat(shop, ST_FAILED, rial, sms_id, stat_card, sender_name, "%s (تلاش %d)" % (detail, n))
                        break
            await wait_for_work(VITRIN_SMS_SECONDS)

    async def _api_watch():
        """Ping each vitrin now, then every 3 minutes. Log only when the state changes."""
        last = {}
        while not _stop_requested:
            states = []
            for shop in shops:
                if shop.get("kind") != "vitrin":
                    continue
                status, error = await asyncio.to_thread(
                    post_signed_json,
                    shop.get("api_url") or "",
                    shop.get("api_token") or "",
                    vitrin_ping_payload(shop.get("name") or ""),
                )
                health = classify_http_health(status, error)
                states.append(health)
                signature = (health, "clock" if error == "clock_skew" else "")
                if last.get(shop["id"]) == signature:
                    continue
                last[shop["id"]] = signature
                if health == "connected":
                    activity.appendLog("🟢 %s: سایت پاسخ داد" % shop["label"])
                elif health == "auth":
                    if error == "clock_skew":
                        activity.appendLog("❌ %s: اختلاف ساعت گوشی با سرور بیشتر از ۵ دقیقه است. ساعت را درست کنید؛ این خطای فیلترشکن نیست." % shop["label"])
                    else:
                        activity.appendLog("❌ %s: توکن رد شد. توکن را در فروشگاه درست کنید؛ این خطای فیلترشکن نیست." % shop["label"])
                else:
                    activity.appendLog("⚠️ %s: سایت در دسترس نیست. سه دقیقهٔ دیگر دوباره چک می‌شود." % shop["label"])
            if any(item == "connected" for item in states):
                _set_channel(activity, "api", "connected")
            elif any(item == "auth" for item in states):
                _set_channel(activity, "api", "auth")
            elif states:
                _set_channel(activity, "api", "error")
            else:
                _set_channel(activity, "api", "disabled")
            await _sleep_chunk(health_interval_seconds())

    async def _dest_watch():
        """§6.2: ping each virabot destination on start and every 15 min; pick deposit or legacy click mode."""
        while not _stop_requested:
            states = []
            for shop in shops:
                dest = shop.get("dest")
                if _stop_requested:
                    return
                if not dest or shop["kind"] != "kiosk" or not dest.get("enabled"):
                    continue
                status, body, error = await asyncio.to_thread(
                    post_signed_json_body,
                    dr.api_action_url(dest["api"], "ping"),
                    dest["token"],
                    dr.ping_body(dest["store"], app_version),
                )
                prev = _mode_of(shop)
                mode, info = dr.decide_mode(prev, status, body, error, dest["store"])
                if error == "clock_skew":
                    activity.appendLog("❌ %s: اختلاف ساعت گوشی با سرور بیشتر از ۵ دقیقه است. ساعت را درست کنید؛ این خطای فیلترشکن نیست." % shop["label"])
                row = {"mode": mode, "store": dest["store"], "at": int(time.time())}
                if info.get("capabilities") is not None:
                    row["capabilities"] = info.get("capabilities")
                else:
                    row["capabilities"] = _caps_of(shop)
                if info.get("last_vp1_ping") is not None:
                    row["last_vp1_ping"] = info.get("last_vp1_ping")
                row["unknown"] = bool(info.get("unknown"))
                dest_modes[shop["id"]] = row
                _save_modes()
                if error == "clock_skew":
                    states.append("auth")
                elif info.get("unknown"):
                    states.append("error")
                elif status == 401:
                    states.append("auth")
                else:
                    states.append("connected")
                if error != "clock_skew" and (mode != prev or info.get("unknown")):
                    if info.get("unknown"):
                        activity.appendLog("⚠️ %s: سرور ربات پاسخ نداد؛ حالت قبلی (%s) نگه داشته شد" % (
                            shop["label"], "تأیید خودکار" if prev == "deposit" else "زدن دکمه"))
                    elif mode == "deposit":
                        activity.appendLog("🟢 %s: تأیید خودکار سرور روشن است؛ واریزها مستقیم به ربات فرستاده می‌شوند" % shop["label"])
                    else:
                        activity.appendLog("ℹ️ %s: تأیید خودکار سرور خاموش است؛ مثل قبل دکمهٔ تأیید زده می‌شود" % shop["label"])
            if not has_vitrin and states:
                if any(x == "connected" for x in states):
                    _set_channel(activity, "api", "connected")
                elif any(x == "auth" for x in states):
                    _set_channel(activity, "api", "auth")
                else:
                    _set_channel(activity, "api", "error")
            await _sleep_chunk(dr.PING_SECONDS)

    def _pick_hint(shop, rial, now):
        hints = [h for h in order_hints.get(shop["id"], []) if now - h["at"] < dr.HINT_SECONDS]
        same = [h for h in hints if h["rial"] == int(rial) and h["id_order"]]
        if len(same) != 1:
            return ""
        order_hints[shop["id"]] = [h for h in hints if h is not same[0]]
        return same[0]["id_order"]

    async def _collect_deposits(shop, now):
        dest = shop["dest"]
        for sender_key, cards_same in _by_sender(shop).items():
            card = cards_same[0]
            numbers = [c.get("number") or "" for c in cards_same if c.get("number")]
            for dep in safe_fresh_deposits(activity, card.get("sender"), card.get("rule")):
                problem = dr.ts_problem(dep.get("ts"), now)
                if problem:
                    consume_sms(work_dir, dep["sms_id"])
                    activity.appendLog(f"⚠️ {shop['label']!s}: پیامک واریز با زمان نامعتبر ({problem!s}) کنار گذاشته شد")
                    continue
                pick, owners = _route(shop, dep, sender_key, cards_same)
                if shop["id"] not in owners:
                    continue
                if len(owners) > 1:
                    action, winner = await _shared_or_send(dep, owners, pick, card.get("sender") or "")
                    if action == "single" and winner == shop["id"]:
                        pass
                    else:
                        if action not in ("handled", "review", "retry"):
                            _shared_review(dep, owners, pick, card.get("sender") or "")
                        continue
                dep["dest_last4"] = pick["dest_last4"]
                dep["payer_last4"] = pick["payer_last4"]
                dep["bank"] = dr.bank_code(card.get("sender"), numbers[0] if numbers else "", card.get("bank_override") or "")
                dep["sender"] = card.get("sender") or ""
                key = dr.vp1.dedup_key(dest["store"], int(dep["rial"]), int(dep["ts"]))
                existing = outbox.rows.get(key)
                if existing is not None:
                    if existing.get("state") != "open":
                        consume_sms(work_dir, dep["sms_id"])
                    continue
                row = outbox.add(shop["id"], dest, dep, now)
                if row is not None:
                    row["card_last4"] = pick["card_last4"]
                    row["sms_card_last4"] = pick["sms_card_last4"]
                    row["sms_account_last4"] = pick["sms_account_last4"]
                    row["label"] = shop["label"]
                    activity.appendLog("📥 %s: واریز %s ریال در صف ارسال قرار گرفت" % (shop["label"], f"{int(dep['rial']):,}"))

    def _send_sms_lines(dest, text):
        last = "error"
        for line in dest.get("lines") or []:
            try:
                last = str(activity.sendVp1Sms(line, text))
            except Exception as exc:
                last = "error:%s" % exc
            if last == "ok" or last == "no_permission":
                return last
        return last

    async def _drain(now):
        noted = {}
        for row in list(outbox.open_rows()):
            if _stop_requested:
                return
            shop = next((x for x in shops if x["id"] == row.get("dest_id")), None)
            if shop is None or not shop.get("dest") or shop["dest"]["store"] != row.get("store"):
                continue
            dest = shop["dest"]
            if dr.ts_problem(row.get("ts"), now) == "stale":
                row["state"] = "expired"
                consume_sms(work_dir, row.get("sms_id"))
                activity.appendLog("⌛ %s: واریز %s ریال بیش از ۳۰ دقیقه ارسال نشد و از صف خارج شد" % (shop["label"], f"{row['rial']:,}"))
                _stat(shop, ST_EXPIRED, row["rial"], row.get("sms_id"), row.get("card_last4") or row.get("dest_last4") or "",
                      row.get("sender") or "", "پیامک بیش از ۳۰ دقیقه مانده بود")
                continue
            if not _uses_pipeline(shop):
                continue
            for action in dr.plan(row, dest, _caps_of(shop), now):
                if action == "https" and shop["kind"] == "vitrin":
                    payload = vitrin_payment_payload(
                        shop.get("name") or "", row["rial"], row["sms_id"], row.get("sender") or "",
                        row.get("card_last4") or "", row["ts"], row.get("tracking") or "",
                        row.get("sms_card_last4") or "", row.get("payer_last4") or "",
                    )
                    status, resp, error = await asyncio.to_thread(post_signed_json_body, dest["api"], dest["token"], payload)
                    row["https_tries"] = row.get("https_tries", 0) + 1
                    act, st, detail = vitrin_outcome(status, resp, error, row["https_tries"])
                    stat_card = row.get("card_last4") or row.get("dest_last4") or ""
                    if act == "done":
                        row["https"] = "done"
                        row["site_status"] = st
                        row["site_detail"] = detail
                    elif act == "poison":
                        row["state"] = "poison"
                        consume_sms(work_dir, row.get("sms_id"))
                        activity.appendLog("⚠️ %s: سایت این واریز را سه بار نپذیرفت؛ از صف خارج شد" % shop["label"])
                        _stat(shop, ST_FAILED, row["rial"], row.get("sms_id"), stat_card, row.get("sender") or "", detail)
                    else:
                        if act == "auth":
                            row["next_https"] = now + 180
                            activity.appendLog("❌ %s: %s (تلاش %d)؛ پیامک مصرف نشد. این خطای فیلترشکن نیست." % (shop["label"], detail, row["https_tries"]))
                        else:
                            row["next_https"] = now + dr.backoff(row["https_tries"])
                            activity.appendLog("⚠️ %s: %s (تلاش %d)؛ پیامک نگه داشته شد تا دوباره ارسال شود." % (
                                shop["label"], "سایت مشغول بود" if detail == "سایت مشغول بود" else "سایت جواب نداد", row["https_tries"]))
                        _stat(shop, ST_FAILED, row["rial"], row.get("sms_id"), stat_card, row.get("sender") or "",
                              "%s (تلاش %d)" % (detail, row["https_tries"]))
                elif action == "https":
                    hint = row.get("id_order") or _pick_hint(shop, row["rial"], now)
                    if hint:
                        row["id_order"] = hint
                    body = dr.confirm_body(dest, row, hint)
                    status, resp, error = await asyncio.to_thread(
                        post_signed_json_body, dr.api_action_url(dest["api"], "confirm_by_deposit"), dest["token"], body)
                    row["https_tries"] = row.get("https_tries", 0) + 1
                    outcome, wait = dr.confirm_outcome(status, resp, error, row["https_tries"])
                    if outcome == "done":
                        row["https"] = "done"
                        result = (resp or {}).get("result") or ""
                        row["site_status"] = site_result_status(result)
                        row["site_detail"] = site_result_detail(row["site_status"], resp)
                        if result == "confirmed":
                            activity.appendLog("✅ %s: سفارش %s با واریز %s ریال خودکار تأیید شد" % (
                                shop["label"], (resp or {}).get("id_order") or "", f"{row['rial']:,}"))
                    elif outcome == "legacy":
                        dest_modes[shop["id"]] = {"mode": "legacy", "store": dest["store"], "at": int(now),
                                                  "capabilities": _caps_of(shop)}
                        _save_modes()
                        activity.appendLog("ℹ️ %s: سرور گفت تأیید خودکار خاموش است؛ به حالت زدن دکمه برگشت" % shop["label"])
                    elif outcome == "auth":
                        row["next_https"] = now + wait
                        if error == "clock_skew":
                            activity.appendLog("❌ %s: اختلاف ساعت گوشی با سرور بیشتر از ۵ دقیقه است (تلاش %d)؛ پیامک مصرف نشد." % (shop["label"], row["https_tries"]))
                        else:
                            activity.appendLog("❌ %s: توکن رد شد (تلاش %d)؛ پیامک مصرف نشد." % (shop["label"], row["https_tries"]))
                    elif outcome == "poison":
                        row["state"] = "poison"
                        consume_sms(work_dir, row.get("sms_id"))
                        activity.appendLog("⚠️ %s: سرور این واریز را سه بار نپذیرفت (%s)؛ از صف خارج شد" % (
                            shop["label"], (resp or {}).get("error") or status))
                        _stat(shop, ST_FAILED, row["rial"], row.get("sms_id"), row.get("card_last4") or row.get("dest_last4") or "",
                              row.get("sender") or "", "سرور واریز را نپذیرفت")
                    else:
                        row["next_https"] = now + wait
                        activity.appendLog("⚠️ %s: ارسال تأیید واریز ناموفق بود (تلاش %d)؛ دوباره تلاش می‌شود." % (shop["label"], row["https_tries"]))
                        _stat(shop, ST_FAILED, row["rial"], row.get("sms_id"), row.get("card_last4") or row.get("dest_last4") or "",
                              row.get("sender") or "", "ارسال ناموفق بود (تلاش %d)" % row["https_tries"])
                elif action == "vp1":
                    allowed, why = outbox.vp1_allowed(row["key"], now, vp1_per_day)
                    if not allowed:
                        if why == "sent_before":
                            row["vp1"] = "sent"
                        else:
                            row["next_vp1"] = now + (dr.VP1_MIN_GAP_SECONDS if why == "gap" else 300)
                            if why in ("hour", "day") and noted.get("cap") != why:
                                noted["cap"] = why
                                activity.appendLog("⚠️ سقف ارسال پیامک VP1 (%s) پر شده است" % ("ساعتی" if why == "hour" else "روزانه"))
                        continue
                    text = dr.build_vp1(dest, row["rial"], row["ts"], row.get("bank") or "GEN", row.get("dest_last4") or "")
                    if not text:
                        row["vp1"] = "invalid"
                        continue
                    outbox.note_vp1_attempt(now)
                    result = await asyncio.to_thread(_send_sms_lines, dest, text)
                    row["vp1_tries"] = row.get("vp1_tries", 0) + 1
                    if result == "ok":
                        row["vp1"] = "sent"
                        outbox.note_vp1_sent(row["key"], now)
                        activity.appendLog("✉️ %s: پیامک VP1 برای واریز %s ریال به خط پنل فرستاده شد" % (shop["label"], f"{row['rial']:,}"))
                    elif result == "no_permission":
                        row["next_vp1"] = now + 600
                        if noted.get("perm") is None:
                            noted["perm"] = True
                            activity.appendLog("❌ اجازهٔ ارسال پیامک داده نشده است؛ پیامک VP1 فرستاده نشد")
                    else:
                        row["next_vp1"] = now + dr.backoff(row["vp1_tries"])
                        activity.appendLog("⚠️ %s: ارسال پیامک VP1 ناموفق بود (%s)" % (shop["label"], result))
            if dr.row_finished(row, dest, _caps_of(shop)):
                row["state"] = "done"
                consume_sms(work_dir, row.get("sms_id"))
                final = row.get("site_status") or ST_SENT
                _stat(shop, final, row["rial"], row.get("sms_id"), row.get("card_last4") or row.get("dest_last4") or "",
                      row.get("sender") or "", row.get("site_detail") or site_result_detail(final, None))
            outbox.save()

    async def _deposit_pipeline():
        """§6.3: bank SMS → outbox → HTTPS (signed) and/or VP1 SMS. Runs every 15 s."""
        while not _stop_requested:
            now = time.time()
            try:
                for shop in shops:
                    if _stop_requested:
                        return
                    if _uses_pipeline(shop):
                        await _collect_deposits(shop, now)
                await _drain(now)
                outbox.prune(now)
                outbox.save()
            except Exception as exc:
                activity.appendLog("⚠️ صف واریز: %s" % exc)
            await wait_for_work(VITRIN_SMS_SECONDS)

    _tg_state = {"v": "idle"}
    _bale_state = {"v": "idle"}

    async def _main():
        if not shops:
            activity.setConnection("error")
            activity.appendLog("❌ فروشگاه یا کارتی تعریف نشده است.")
            return
        tasks = []
        if need_tg:
            tasks.append(asyncio.create_task(_telegram_main()))
        else:
            _set_channel(activity, "telegram", "disabled")
        if need_bale:
            tasks.append(asyncio.create_task(_bale_main()))
        else:
            _set_channel(activity, "bale", "disabled")
        if has_vitrin:
            tasks.append(asyncio.create_task(_vitrin_sms()))
            tasks.append(asyncio.create_task(_api_watch()))
        elif not has_bot_dest:
            _set_channel(activity, "api", "disabled")
        if has_bot_dest:
            tasks.append(asyncio.create_task(_dest_watch()))
        if has_vitrin or has_bot_dest:
            tasks.append(asyncio.create_task(_deposit_pipeline()))
        if not tasks:
            activity.setConnection("error")
            activity.appendLog("❌ هیچ کانالی برای این فروشگاه‌ها روشن نیست.")
            return
        activity.appendLog("🟢 ViraPay active: %s" % ", ".join(s["label"] for s in shops))
        activity.appendLog("🧭 عبارت تشخیص: %s | دکمه تأیید: %s" % (" ؛ ".join(triggers), approve_label))
        activity.appendLog("🔁 اتصال هر ۳ دقیقه دوباره چک می‌شود.")
        await asyncio.gather(*tasks, return_exceptions=True)

    try:
        loop.run_until_complete(_main())
    except Exception as exc:
        activity.setConnection("error")
        activity.appendLog("❌ Gateway Error: %s" % exc)
    finally:
        _gw_loop = None
        _gw_client = None
        _bale_user = None
        _wake_event = None
        _stop_requested = False

