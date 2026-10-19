import os
import re
import json
import time
import asyncio
from telethon import TelegramClient, events
from telethon.errors import SessionPasswordNeededError

# Official Telegram public client credentials (Desktop) used as defaults
# so users do not need to register an app on my.telegram.org.
DEFAULT_API_ID = 2040
DEFAULT_API_HASH = "b18441a1ff607e10a989891a5462e627"

_phone_code_hash = None
_used_sms_ids = set()
_gw_loop = None
_gw_client = None

SMS_MAX_AGE_MS = 30 * 60 * 1000  # only SMS received in the last 30 minutes
_USED_FILE = "used_sms.json"

# Persian / Arabic-Indic digits -> ASCII, so "+۵٬۰۰۰" is read as "+5,000"
_DIGIT_MAP = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")

_DEPOSIT_WORDS = ["واریز", "ایداع", "deposit", "variz"]
_WITHDRAW_WORDS = ["برداشت", "withdraw", "bardasht", "انتقال از", "خرید"]


def _normalize(text):
    return (text or "").translate(_DIGIT_MAP).replace("٬", ",").replace("،", ",")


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
        with open(os.path.join(work_dir, _USED_FILE), "w", encoding="utf-8") as f:
            json.dump(ids, f)
    except Exception:
        pass


# ------------------------------------------------------------ SMS format rules

def build_rule(sample):
    """
    Learn how this bank writes a DEPOSIT from a sample SMS:
      - "plus": the amount is written like +5,000,000
      - "word": otherwise, a deposit keyword (واریز, deposit...) found in the sample
    """
    s = _normalize(sample).lower()
    if re.search(r"\+\s?\d[\d,]*", s):
        return {"plus": True, "word": None}
    for w in _DEPOSIT_WORDS:
        if w in s:
            return {"plus": False, "word": w}
    return {"plus": False, "word": None}


def amount_matches(body, rial, rule=None):
    """True only for a DEPOSIT of exactly `rial` rials ("+5,000" must not match "+5,000,000")."""
    rule = rule or {"plus": True, "word": None}
    body = _normalize(body)
    low = body.lower()
    num = r"(?:" + re.escape(f"{rial:,}") + "|" + re.escape(str(rial)) + r")"
    tail = r"(?!\d|,\d)"

    if rule.get("plus"):
        return re.search(r"\+\s?" + num + tail, body) is not None

    m = re.search(r"(?<![\d,.])([-−–]?)\s?" + num + tail, body)
    if not m or m.group(1):  # amount missing, or written with a minus sign
        return False
    if any(w in low for w in _WITHDRAW_WORDS):
        return False
    word = rule.get("word")
    return (word in low) if word else True


def check_bank_sms(activity, expected_rial, sender_hint, rule=None, work_dir=None):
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
        if sender_hint and sender_hint.lower() in sender.lower() and amount_matches(body, expected_rial, rule):
            _used_sms_ids.add(sms_id)
            if work_dir:
                _save_used(work_dir)
            return True, body

    return False, None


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

def stop_gateway():
    """Called by the Android service on stop: disconnects Telethon so the loop ends."""
    loop, client = _gw_loop, _gw_client
    if loop is None or client is None:
        return

    async def _stop():
        await client.disconnect()

    asyncio.run_coroutine_threadsafe(_stop(), loop)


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


def start_gateway_loop(activity, work_dir, api_id, api_hash, config_json):
    """
    config_json = {"bots": [{"id","bot_id","username","admin",
                             "cards": [{"number","holder","sample","sender"}]}]}
    Every card belongs to exactly one bot; a bot may have several cards.
    """
    global _gw_loop, _gw_client
    aid, ahash = _resolve_credentials(api_id, api_hash)
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    session_path = os.path.join(work_dir, "virapay_session")
    client = TelegramClient(session_path, aid, ahash, loop=loop)
    _gw_loop, _gw_client = loop, client
    _load_used(work_dir)

    bots = {}
    for b in json.loads(config_json).get("bots", []):
        uname = (b.get("username") or "").strip().lstrip("@").lower()
        cards = []
        for c in b.get("cards", []):
            number = (c.get("number") or "").strip()
            sender = (c.get("sender") or "").strip()
            if number and sender:  # an empty sender hint would match every SMS
                cards.append({
                    "number": number,
                    "sender": sender,
                    "rule": build_rule(c.get("sample", "")),
                })
        if uname and cards:
            bots[uname] = {
                "id": b.get("id"),
                "bot_id": str(b.get("bot_id") or ""),
                "username": uname,
                "admin": (b.get("admin") or "").lstrip("@"),
                "cards": cards
            }

    orders_state = {}

    @client.on(events.NewMessage(chats=list(bots.keys())))
    async def handler(event):
        chat = await event.get_chat()
        uname = (getattr(chat, "username", None) or "").lower()
        bot = bots.get(uname)
        if bot is None:
            return

        if bot["bot_id"] and event.sender_id and str(event.sender_id) != bot["bot_id"]:
            return  # not really from this bot

        key = bot["id"]
        msg_text = event.raw_text or ""

        # 1. New order notification
        is_order_message = any(w in msg_text for w in ["درخواست خرید", "سفارش جدید", "ثبت سفارش", "فاکتور خرید"])
        has_currency = "تومان" in msg_text or "ریال" in msg_text
        if is_order_message and has_currency:
            rial = _extract_order_rial(msg_text)
            if rial:
                orders_state[key] = {"rial": rial, "has_receipt": False}
                toman = rial // 10
                activity.appendLog(f"🔔 @{uname}: سفارش جدید / new order {toman:,} Tomans")

        # 2. Receipt photo/document attachment
        if (event.photo or event.document) and key in orders_state:
            activity.appendLog(f"📸 @{uname}: عکس یا فایل فیش دریافت شد / receipt photo received")
            orders_state[key]["has_receipt"] = True

        # 3. Confirmation prompt ("آیا سند واریزی فوق مورد تایید است")
        is_confirm_prompt = any(w in msg_text for w in [
            "آیا سند واریزی فوق مورد تایید است",
            "آیا سند واریزی مورد تایید است",
            "سند واریزی فوق مورد تایید است",
            "مورد تایید است",
            "تایید واریز",
            "تایید فیش"
        ])

        if is_confirm_prompt and key in orders_state:
            order = orders_state[key]
            rial = order["rial"]
            activity.appendLog(f"🔍 @{uname}: بررسی پیامک {rial:,} ریال / checking SMS")

            for _ in range(6):
                for card in bot["cards"]:
                    ok, _body = check_bank_sms(activity, rial, card["sender"], card["rule"], work_dir)
                    if ok:
                        last4 = card["number"][-4:]
                        activity.appendLog(f"✅ @{uname}: پیامک کارت ••••{last4} تایید شد / SMS verified")
                        if event.buttons:
                            # Intelligently find confirmation button
                            clicked = False
                            for r_idx, row in enumerate(event.buttons):
                                for c_idx, btn in enumerate(row):
                                    btext = getattr(btn, 'text', '') or ''
                                    if any(w in btext for w in ["تایید", "تأیید", "قبول", "مورد تایید", "ارسال سفارش"]):
                                        await event.click(r_idx, c_idx)
                                        clicked = True
                                        break
                                if clicked:
                                    break
                            if not clicked:
                                await event.click(0, 0)

                            activity.appendLog(f"🎉 @{uname}: پرداخت تایید شد / payment confirmed")

                        activity.recordTransaction(uname, card["number"], int(rial), True)
                        del orders_state[key]
                        return

                await asyncio.sleep(10)

            activity.appendLog(f"⏳ @{uname}: پیامک منطبق یافت نشد / SMS timeout")
            activity.recordTransaction(uname, "", int(rial), False)

    async def _main():
        activity.setConnection("connecting")
        await client.connect()
        if not await client.is_user_authorized():
            activity.setConnection("error")
            activity.appendLog("❌ Telegram session not authorized. Please login first. / ابتدا وارد تلگرام شوید.")
            return

        me = await client.get_me()
        my_name = (getattr(me, "username", None) or "").lower()
        for b in bots.values():
            if b["admin"] and my_name and b["admin"].lower() != my_name:
                activity.appendLog(f"⚠️ @{b['username']}: ادمین @{b['admin']} با اکانت واردشده (@{my_name}) یکی نیست")

        activity.setConnection("connected")
        activity.appendLog(f"🟢 ViraPay active: {', '.join('@' + u for u in bots)}")
        await client.run_until_disconnected()

    try:
        loop.run_until_complete(_main())
    except Exception as e:
        activity.setConnection("error")
        activity.appendLog(f"❌ Gateway Error: {str(e)}")
    finally:
        _gw_loop = None
        _gw_client = None
