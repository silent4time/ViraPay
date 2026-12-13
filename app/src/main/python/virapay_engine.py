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

import deposit_route as dr

_used_sms_ids = set()
_gw_loop = None
_stop_requested = False
_wake_event = None
_wake_seq = 0

LINK_CHECK_SECONDS = 180  # every shop webhook (site or bot) is pinged on this cadence
SMS_MAX_AGE_MS = int(dr.CATCH_UP_SECONDS * 1000)  # A1: 1800 s, same as deposit_route
_USED_FILE = "used_sms.json"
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


# ------------------------------------------------------------- shop helpers

SHOP_KINDS = ("vitrin", "kiosk")  # vitrin = site (ViraCard), kiosk = bot (virabot)
BUSY_DETAIL = "فروشگاه مشغول بود"


def shop_kind(raw):
    """vitrin (site) or kiosk (bot). Anything else is an old bot shop."""
    kind = (raw or "kiosk").strip().lower()
    return kind if kind in SHOP_KINDS else "kiosk"


def shop_place(shop):
    """Persian name of the receiving side for log lines: a site or a bot server."""
    return "سایت" if (shop or {}).get("kind") == "vitrin" else "سرور ربات"


def shop_label(kind, name, shop_id=""):
    """«سایت «نام»» or «ربات «نام»» for the live log."""
    prefix = "سایت" if shop_kind(kind) == "vitrin" else "ربات"
    name = (name or "").strip()
    if name:
        return "%s «%s»" % (prefix, name)
    return "%s %s" % (prefix, shop_id or "")


def shop_stats_key(shop):
    """Value stored on a transaction: the shop name (the app matches it to the shop row)."""
    return (shop.get("name") or "").strip() or str(shop.get("id") or "")


def exc_text(exc):
    text = str(exc).strip()
    if text:
        return text
    return type(exc).__name__ or "خطای نامشخص"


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
    """Called by the Android service on stop: every loop sees the flag and the wake ends any wait."""
    global _stop_requested
    _stop_requested = True
    _signal_wake()


def _set_channel(activity, name, state):
    """Push one channel's state. Only `api` (the shop webhooks) is left."""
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


def vitrin_ping_payload(store_name, amount_mode=""):
    payload = {"event": "ping", "source": "virapay", "store": store_name or ""}
    if amount_mode in ("fixed", "unique"):
        payload["amount_mode"] = amount_mode
    return payload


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


def resolve_shared_inquiry(owner_ids, answers):
    """Where a shared-card SMS goes after every owner shop (site or bot, same webhook) was asked.

    ("send", shop_id) only when exactly one shop said yes and every other shop said no.
    Any error/timeout/429/5xx is ("retry", None): the customer may enter the payment a few seconds later.
    A missing answer, an old server without /inquiry (404), `ambiguous`, or two yeses is ("review", None),
    so one deposit is never confirmed twice.
    """
    owners = list(dict.fromkeys(owner_ids or []))
    if not owners:
        return ("review", None)
    answers = answers or {}
    if any(answers.get(sid) == "error" for sid in owners):
        return ("retry", None)
    if any(answers.get(sid) not in ("yes", "no") for sid in owners):
        return ("review", None)
    yeses = [sid for sid in owners if answers.get(sid) == "yes"]
    if len(yeses) == 1:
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
        return "فروشگاه واریز را نگه داشت؛ سفارش منطبقی پیدا نشد"
    if status == ST_REVIEW:
        return "برای بررسی دستی در فروشگاه ثبت شد"
    return "برای فروشگاه ارسال شد"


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
    """What to do with a deposit after the signed `payment` POST (site or bot, same rules).

    Returns (action, stats_status, detail): action is done | retry | auth | poison.
    A `busy` reply is a retry (the site did not store it); a 2xx reply is final even when no order matched.
    A 401 is «توکن رد شد» unless the response Date shows the phone clock is outside the 300s window."""
    if status in (401, 403):
        if error == "clock_skew":
            return "auth", ST_FAILED, "اختلاف ساعت"
        return "auth", ST_FAILED, "توکن رد شد"
    if error or status is None:
        return "retry", ST_FAILED, "فروشگاه جواب نداد"
    if 200 <= status < 300:
        result = str((body or {}).get("result") or "").strip().lower() if isinstance(body, dict) else ""
        if result == "busy":
            return "retry", ST_FAILED, BUSY_DETAIL
        st = site_result_status(result)
        return "done", st, site_result_detail(st, body)
    if status == 400:
        if tries >= 3:
            return "poison", ST_FAILED, "فروشگاه واریز را نپذیرفت (۴۰۰)"
        return "retry", ST_FAILED, "فروشگاه واریز را نپذیرفت (۴۰۰)"
    if status == 429:
        return "retry", ST_FAILED, "فروشگاه درخواست را محدود کرد"
    return "retry", ST_FAILED, "خطای سرور فروشگاه (%s)" % status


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


def probe_shop(api_url, api_token, shop_name="", amount_mode=""):
    """UI «تست اتصال»: the signed `ping` a running gateway sends to a shop webhook (site or bot).

    Returns a JSON string {ok, status, error, inquiry}. `inquiry` is True when the server lists it
    in `features`. Never returns the token."""
    url = safe_vitrin_url(api_url)
    token = (api_token or "").strip()
    if not url:
        return json.dumps({"ok": False, "status": None, "error": "نشانی باید https باشد", "inquiry": False}, ensure_ascii=False)
    if not token:
        return json.dumps({"ok": False, "status": None, "error": "توکن ثبت نشده", "inquiry": False}, ensure_ascii=False)
    status, body, error = post_signed_json_body(url, token, vitrin_ping_payload(shop_name, amount_mode))
    health = classify_http_health(status, error)
    if error == "clock_skew":
        shown = "اختلاف ساعت"
    elif health == "auth":
        shown = "توکن رد شد"
    else:
        shown = error or ""
    features = (body or {}).get("features") if isinstance(body, dict) else None
    has_inquiry = isinstance(features, list) and "inquiry" in [str(x).strip().lower() for x in features]
    return json.dumps({"ok": health == "connected", "status": status, "error": shown, "inquiry": has_inquiry},
                      ensure_ascii=False)


def probe_destination(dest_json, app_version="", api_url="", api_token="", shop_name=""):
    """UI «تست HTTPS» of a site's QR destination: the same webhook ping as «تست اتصال»."""
    return probe_shop(api_url, api_token, shop_name)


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
def start_gateway_loop(activity, work_dir, config_json):
    """
    One delivery path for every shop: a site (vitrin, ViraCard) and a bot (kiosk, virabot)
    both get the same signed HTTPS webhook — `ping` and `payment` on the shop's /hook URL,
    and `inquiry` (/inquiry) when one card is linked to several shops.
    The license shop is the only one that also talks to its backup Telegram/Bale bot,
    and only when two buyers are waiting on the same amount.
    """
    global _gw_loop, _stop_requested, _wake_event
    import license_manager as lm
    _stop_requested = False
    cfg = json.loads(config_json)
    vp1_per_day = int(cfg.get("vp1_per_day") or dr.VP1_MAX_PER_DAY)

    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    _gw_loop = loop
    _wake_event = asyncio.Event()
    _load_used(work_dir)

    shops = []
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
        kind = shop_kind(b.get("kind"))
        shop_name = (b.get("name") or "").strip()
        label = shop_label(kind, shop_name, b.get("id"))
        api_url = safe_vitrin_url(b.get("api_url") or "")
        api_token = (b.get("api_token") or "").strip()
        dest = dr.clean_destination(b.get("dest"))
        if dest and kind != "vitrin":
            # The old bot QR (confirm_by_deposit) is gone: a bot uses the same webhook as a site.
            activity.appendLog("ℹ️ %s: مقصد QR قدیمی ربات دیگر استفاده نمی‌شود؛ واریز فقط با وب‌هوک فرستاده می‌شود" % label)
            dest = None
        elif dest and dest["kind"] != "wc":
            activity.appendLog("⚠️ %s: نوع مقصد QR با نوع فروشگاه نمی‌خواند؛ پیامک VP1 برای آن خاموش ماند" % label)
            dest = None
        if dest:
            # A site destination posts to the same /hook with the shop's own token.
            dest["api"] = api_url or ""
            dest["token"] = api_token
        sender = (b.get("sms_sender") or "").strip()
        if sender and not any((c.get("sender") or "").strip() == sender for c in cards):
            cards.append({
                "key": "legacy:%s" % b.get("id"),
                "number": "",
                "sender": sender,
                "rule": build_rule(b.get("sms_sample") or ""),
            })
        if not api_url or not api_token:
            activity.appendLog("⚠️ %s: نشانی وب‌هوک (https) یا توکن ثبت نشده؛ این فروشگاه تا ثبت آن‌ها غیرفعال است" % label)
            continue
        if not cards:
            activity.appendLog("⚠️ %s: هیچ کارتی به این فروشگاه وصل نیست" % label)
            continue
        shops.append({
            "id": b.get("id"),
            "name": shop_name,
            "cards": cards,
            "label": label,
            "kind": kind,
            "api_url": api_url,
            "api_token": api_token,
            "backup_telegram": (b.get("backup_telegram") or "").strip(),
            "backup_bale": (b.get("backup_bale") or "").strip(),
            "dest": dest,
        })

    shops_by_id = {s["id"]: s for s in shops}
    license_desk = lm.ManagerDesk(work_dir, activity.appendLog)
    for _shop in shops:
        if _shop.get("id") == lm.LICENSE_SHOP_ID:
            license_desk.attach("local://license", "local", activity)
            license_desk.set_archive(cfg.get("license_archive") or {})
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

    # SPEC §6: a site destination with VP1 SMS goes through the outbox pipeline.
    outbox = dr.Outbox(work_dir)

    def _uses_pipeline(shop):
        dest = shop.get("dest")
        if not dest or not dest.get("enabled"):
            return False
        return dest["deliver"] != "https"  # https-only shops stay on the direct webhook loop

    async def _sleep_chunk(seconds):
        left = float(seconds)
        while left > 0 and not _stop_requested:
            step = min(1.0, left)
            await asyncio.sleep(step)
            left -= step

    _stat_failed = []

    def _stat(shop, status, rial, sms_id, card="", bank="", detail=""):
        """One transaction row per SMS id: created on the first result, updated on every later one."""
        try:
            activity.recordTransactionStatus(
                shop_stats_key(shop), card or "", int(rial), str(sms_id or ""), status,
                "سایت" if shop.get("kind") == "vitrin" else "ربات", bank or "", "", detail or "",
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

    async def _ask_shops(targets, dep, pick, sender_name):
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

        async def one(target):
            payload_for_shop = dict(payload)
            payload_for_shop["store"] = target.get("name") or ""
            status, body, error = await asyncio.to_thread(
                post_signed_json_body,
                inquiry_url(target.get("api_url") or ""),
                target.get("api_token") or "",
                payload_for_shop,
                10,
            )
            return target["id"], classify_inquiry(status, body, error)

        pairs = await asyncio.gather(*(one(target) for target in targets))
        return dict(pairs)

    def _log_delivered(shop, st, rial):
        amount = f"{int(rial):,}"
        where = shop_place(shop)
        if st == ST_CONFIRMED:
            activity.appendLog("✅ %s: واریز %s ریال به %s رسید و سفارش تأیید شد" % (shop["label"], amount, where))
        elif st == ST_NO_MATCH:
            activity.appendLog("ℹ️ %s: واریز %s ریال به %s رسید ولی سفارش منطبقی نبود؛ فروشگاه آن را نگه داشت" % (shop["label"], amount, where))
        elif st == ST_REVIEW:
            activity.appendLog("🟡 %s: واریز %s ریال به %s رسید و برای بررسی دستی ثبت شد" % (shop["label"], amount, where))
        else:
            activity.appendLog("🟢 %s: واریز %s ریال به %s ارسال شد" % (shop["label"], amount, where))

    def _log_retry(shop, action, detail, n):
        if action == "auth":
            activity.appendLog("❌ %s: %s (تلاش %d)؛ پیامک مصرف نشد. این خطای فیلترشکن نیست." % (shop["label"], detail, n))
        elif detail == BUSY_DETAIL:
            activity.appendLog("⏳ %s: %s (تلاش %d)؛ پیامک نگه داشته شد تا دوباره ارسال شود." % (shop["label"], BUSY_DETAIL, n))
        else:
            activity.appendLog("⚠️ %s: %s جواب نداد (تلاش %d)؛ پیامک نگه داشته شد تا دوباره ارسال شود." % (shop["label"], shop_place(shop), n))

    async def _post_payment(shop, dep, pick, sender_name):
        """The signed `payment` webhook. Retries and the 30-minute expiry use the same maps for every shop."""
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
        if shop.get("id") == lm.LICENSE_SHOP_ID:
            try:
                raw = activity.settleLicense(str(int(rial)), str(sms_id), str(int(dep.get("occurred_at") or dep.get("ts") or 0)))
                resp = json.loads(str(raw))
                if resp.get("error") == "no_key":
                    status, resp, error = 0, None, "no_key"
                else:
                    status, error = 200, None
            except Exception as exc:
                status, resp, error = 0, None, str(exc)
        else:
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
                activity.appendLog("⚠️ %s: %s واریز %s ریال را سه بار نپذیرفت؛ کنار گذاشته شد" % (shop["label"], shop_place(shop), f"{int(rial):,}"))
            else:
                _log_delivered(shop, st, rial)
            _stat(shop, st if action == "done" else ST_FAILED, rial, sms_id, stat_card, sender_name, detail)
            if action == "done" and shop.get("id") == lm.LICENSE_SHOP_ID and isinstance(resp, dict):
                if resp.get("result") == "confirmed" and resp.get("token") and resp.get("device"):
                    license_desk.archive(resp.get("device"), resp.get("months"), resp.get("token"), resp.get("order_id") or "")
                if st == ST_REVIEW:
                    orders = resp.get("orders")
                    if isinstance(orders, list) and len(orders) > 1:
                        license_desk.note_review(
                            "local://license",
                            "local",
                            {"telegram": shop.get("backup_telegram") or "", "bale": shop.get("backup_bale") or ""},
                            int(rial or 0),
                            int(dep.get("occurred_at") or dep.get("ts") or 0) or int(time.time()),
                            sms_id,
                            orders,
                        )
            return True
        vitrin_tries[tkey] = n
        row = vitrin_pending.setdefault(tkey, {
            "rial": int(rial or 0), "card": stat_card, "bank": sender_name,
            "at": int(dep.get("occurred_at") or dep.get("ts") or 0) or int(time.time()),
        })
        row["next"] = time.time() + VITRIN_SMS_SECONDS
        _log_retry(shop, action, detail, n)
        _stat(shop, ST_FAILED, rial, sms_id, stat_card, sender_name, "%s (تلاش %d)" % (detail, n))
        return False

    async def _shared_or_send(dep, owners, pick, sender_name):
        """A card linked to several shops (any mix of sites and bots): ask every shop with `inquiry`,
        send `payment` only to the single shop that said yes. Returns 'handled', 'review' or 'retry'."""
        sms_id = dep.get("sms_id")
        async with shared_lock:
            if sms_id in _used_sms_ids or sms_id in shared_done:
                return "handled"
            waiting = [info for (sid, mid), info in vitrin_pending.items() if mid == sms_id]
            if waiting and min(info.get("next") or 0 for info in waiting) > time.time():
                return "retry"
            targets = [shops_by_id[sid] for sid in owners if sid in shops_by_id]
            answers = await _ask_shops(targets, dep, pick, sender_name)
            if sms_id in shared_done or sms_id in _used_sms_ids:
                return "handled"
            action, winner = resolve_shared_inquiry(owners, answers)
            if action == "retry":
                _note_inquiry_wait(dep, owners, sender_name, pick)
                return "retry"
            _drop_inquiry_wait(sms_id)
            target = shops_by_id.get(winner) if action == "send" else None
            if target is None:
                _shared_review(dep, owners, pick, sender_name)
                return "review"
            shared_done.add(sms_id)
        sent = await _post_payment(target, dep, pick, sender_name)
        if not sent:
            shared_done.discard(sms_id)
            return "retry"
        return "handled"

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
        """Drop a webhook send that is still failing after 30 minutes, including a pipeline (VP1) shop."""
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
                        _stat(shop, ST_REVIEW, info["rial"], tkey[1], info.get("card") or "", info.get("bank") or "", "استعلام فروشگاه‌ها تا ۳۰ دقیقه جواب قطعی نداد")
                continue
            shop = shops_by_id.get(tkey[0])
            label = shop["label"] if shop else tkey[0]
            where = shop_place(shop) if shop else "فروشگاه"
            activity.appendLog("⌛ %s: واریز %s ریال تا ۳۰ دقیقه به %s نرسید و دیگر ارسال نمی‌شود" % (label, f"{info['rial']:,}", where))
            if shop:
                _stat(shop, ST_EXPIRED, info["rial"], tkey[1], info.get("card") or "", info.get("bank") or "", "پیامک بیش از ۳۰ دقیقه مانده بود")

    async def _webhook_sms():
        """Push a matched deposit as soon as the SMS arrives, to a site or a bot alike."""
        while not _stop_requested:
            try:
                await _webhook_pass()
            except Exception as exc:
                activity.appendLog("⚠️ ارسال واریز به فروشگاه: %s" % exc_text(exc))
            await wait_for_work(VITRIN_SMS_SECONDS)

    async def _webhook_pass():
        _expire_vitrin_pending()
        for shop in shops:
            if _stop_requested or _uses_pipeline(shop):
                continue
            # Cards of one bank share the SMS sender: read each SMS once per sender, then pick the card by digits.
            for sender_key, cards_same in _by_sender(shop).items():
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
                    sender_name = cards_same[0].get("sender") or ""
                    pick, owners = _route(shop, dep, sender_key, cards_same)
                    if shop["id"] not in owners:
                        continue
                    if len(owners) > 1:
                        await _shared_or_send(dep, owners, pick, sender_name)
                        continue
                    if not await _post_payment(shop, dep, pick, sender_name):
                        break

    async def _api_watch():
        """Ping each shop's webhook now, then every 3 minutes. Log only when the state changes."""
        last = {}
        while not _stop_requested:
            states = []
            for shop in shops:
                if _stop_requested:
                    return
                status, error = await asyncio.to_thread(
                    post_signed_json,
                    shop.get("api_url") or "",
                    shop.get("api_token") or "",
                    vitrin_ping_payload(shop.get("name") or "", shop.get("amount_mode") or ""),
                )
                health = classify_http_health(status, error)
                states.append(health)
                signature = (health, "clock" if error == "clock_skew" else "")
                if last.get(shop["id"]) == signature:
                    continue
                last[shop["id"]] = signature
                if health == "connected":
                    activity.appendLog("🟢 %s: %s پاسخ داد" % (shop["label"], shop_place(shop)))
                elif health == "auth":
                    if error == "clock_skew":
                        activity.appendLog("❌ %s: اختلاف ساعت گوشی با سرور بیشتر از ۵ دقیقه است. ساعت را درست کنید؛ این خطای فیلترشکن نیست." % shop["label"])
                    else:
                        activity.appendLog("❌ %s: توکن رد شد. توکن را در فروشگاه درست کنید؛ این خطای فیلترشکن نیست." % shop["label"])
                else:
                    activity.appendLog("⚠️ %s: %s در دسترس نیست. سه دقیقهٔ دیگر دوباره چک می‌شود." % (shop["label"], shop_place(shop)))
            if any(item == "connected" for item in states):
                _set_channel(activity, "api", "connected")
            elif any(item == "auth" for item in states):
                _set_channel(activity, "api", "auth")
            elif states:
                _set_channel(activity, "api", "error")
            else:
                _set_channel(activity, "api", "disabled")
            await _sleep_chunk(health_interval_seconds())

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
                    await _shared_or_send(dep, owners, pick, card.get("sender") or "")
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
            shop = shops_by_id.get(row.get("dest_id"))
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
            for action in dr.plan(row, dest, [], now):
                if action == "https":
                    payload = vitrin_payment_payload(
                        shop.get("name") or "", row["rial"], row["sms_id"], row.get("sender") or "",
                        row.get("card_last4") or "", row["ts"], row.get("tracking") or "",
                        row.get("sms_card_last4") or "", row.get("payer_last4") or "",
                        row.get("sms_account_last4") or "",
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
                        activity.appendLog("⚠️ %s: %s این واریز را سه بار نپذیرفت؛ از صف خارج شد" % (shop["label"], shop_place(shop)))
                        _stat(shop, ST_FAILED, row["rial"], row.get("sms_id"), stat_card, row.get("sender") or "", detail)
                    else:
                        if act == "auth":
                            row["next_https"] = now + 180
                        else:
                            row["next_https"] = now + dr.backoff(row["https_tries"])
                        _log_retry(shop, act, detail, row["https_tries"])
                        _stat(shop, ST_FAILED, row["rial"], row.get("sms_id"), stat_card, row.get("sender") or "",
                              "%s (تلاش %d)" % (detail, row["https_tries"]))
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
            if dr.row_finished(row, dest, []):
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

    async def _main():
        if not shops:
            activity.setConnection("error")
            _set_channel(activity, "api", "disabled")
            activity.appendLog("❌ فروشگاه آماده‌ای نیست. هر فروشگاه (سایت یا ربات) به نشانی وب‌هوک، توکن و دست‌کم یک کارت نیاز دارد.")
            return
        tasks = [
            asyncio.create_task(_webhook_sms()),
            asyncio.create_task(_api_watch()),
        ]
        manager_bots = {}
        for shop in shops:
            if shop.get("id") != lm.LICENSE_SHOP_ID:
                continue
            if shop.get("backup_telegram"):
                manager_bots["telegram"] = shop["backup_telegram"]
            if shop.get("backup_bale"):
                manager_bots["bale"] = shop["backup_bale"]
        if manager_bots:
            async def _license_manager():
                while not _stop_requested:
                    try:
                        await asyncio.to_thread(license_desk.poll, manager_bots)
                    except Exception as exc:
                        activity.appendLog("⚠️ ربات مدیر لایسنس: %s" % exc)
                    await wait_for_work(3)
            tasks.append(asyncio.create_task(_license_manager()))
        if any(_uses_pipeline(s) for s in shops):
            tasks.append(asyncio.create_task(_deposit_pipeline()))
        activity.appendLog("🟢 ویراپی فعال شد: %s" % "، ".join(s["label"] for s in shops))
        activity.appendLog("🔁 اتصال وب‌هوک فروشگاه‌ها هر ۳ دقیقه دوباره چک می‌شود.")
        await asyncio.gather(*tasks, return_exceptions=True)

    try:
        loop.run_until_complete(_main())
    except Exception as exc:
        activity.setConnection("error")
        activity.appendLog("❌ خطای درگاه: %s" % exc)
    finally:
        _gw_loop = None
        _wake_event = None
        _stop_requested = False
