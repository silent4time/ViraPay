"""Bale admin login via the user web API (balenova), not the bot API.

The shop bot sends an inline «تایید» button into the admin's private chat.
Only that user account can press it, the same way Telethon presses Telegram buttons.
"""
import asyncio
import os
import re


SESSION_NAME = "bale_admin"


def session_path(work_dir):
    return os.path.join(work_dir, SESSION_NAME + ".session")


def has_session(work_dir):
    path = session_path(work_dir)
    return os.path.isfile(path) and os.path.getsize(path) > 0


def normalize_phone(phone):
    digits = re.sub(r"\D", "", phone or "")
    if digits.startswith("0") and len(digits) == 11:
        digits = "98" + digits[1:]
    return digits


def _write_session(work_dir, user_id, jwt):
    path = session_path(work_dir)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write("%s:%s" % (user_id, jwt))


def _client(work_dir):
    from bale import Client
    return Client(session_dir=work_dir, session_name=SESSION_NAME)


def _run(coro):
    return asyncio.run(coro)


def send_login_code(work_dir, phone):
    import json
    normalized = normalize_phone(phone)
    if not normalized:
        return json.dumps({"status": "error", "message": "شماره موبایل را وارد کنید"})

    async def _send():
        client = _client(work_dir)
        return await client.start_phone_auth(normalized)

    try:
        sent = _run(_send())
        tx = str((sent or {}).get("transaction_hash") or "")
        if not tx:
            return json.dumps({"status": "error", "message": "پاسخ بله ناقص بود"})
        with open(os.path.join(work_dir, "bale_tx_hash.txt"), "w", encoding="utf-8") as handle:
            handle.write(tx)
        return json.dumps({"status": "code_sent", "message": "کد ورود بله ارسال شد"})
    except Exception as exc:
        return json.dumps({"status": "error", "message": _friendly(exc)})


def verify_login_code(work_dir, code, password=""):
    import json
    from bale.client import _parse_auth
    from bale.errors import BaleRpcError

    code = (code or "").strip()
    password = (password or "").strip()
    hash_path = os.path.join(work_dir, "bale_tx_hash.txt")
    if not os.path.isfile(hash_path):
        return json.dumps({"status": "error", "message": "اول کد ورود را ارسال کنید"})
    with open(hash_path, encoding="utf-8") as handle:
        tx = handle.read().strip()

    async def _verify():
        client = _client(work_dir)
        try:
            response = await client.validate_code(tx, code)
        except BaleRpcError as exc:
            message = (exc.message or "").lower()
            if "password" in message or "two" in message or exc.code in (9,):
                if not password:
                    return {"status": "2fa_needed", "message": "رمز دوم بله را وارد کنید"}
                response = await client.validate_password(tx, password)
            else:
                raise
        session = _parse_auth(response)
        _write_session(work_dir, session.user_id, session.jwt)
        user = response.get("user") or {}
        name = user.get("name") or user.get("title") or ""
        nick = user.get("nick")
        if isinstance(nick, dict):
            nick = nick.get("value") or ""
        return {
            "status": "success",
            "name": name or "ادمین بله",
            "username": nick or "",
            "id": str(session.user_id),
        }

    try:
        result = _run(_verify())
        if result.get("status") == "success":
            try:
                os.remove(hash_path)
            except OSError:
                pass
        return json.dumps(result)
    except Exception as exc:
        return json.dumps({"status": "error", "message": _friendly(exc)})


def check_session(work_dir):
    import json
    if not has_session(work_dir):
        return json.dumps({"connected": False})

    async def _check():
        client = _client(work_dir)
        await client.connect()
        user = client.user
        name = ""
        username = ""
        user_id = ""
        if user is not None:
            name = getattr(user, "name", "") or getattr(user, "full_name", "") or ""
            username = getattr(user, "username", "") or ""
            user_id = str(getattr(user, "id", "") or "")
        await client.stop()
        return {"connected": True, "name": name, "username": username, "id": user_id}

    try:
        return json.dumps(_run(_check()))
    except Exception as exc:
        return json.dumps({"connected": False, "message": _friendly(exc)})


def logout(work_dir):
    path = session_path(work_dir)
    try:
        os.remove(path)
    except OSError:
        pass
    return "ok"


def _friendly(exc):
    text = str(exc).strip() or exc.__class__.__name__
    mapping = {
        "PHONE_NUMBER_INVALID": "شماره موبایل برای بله نامعتبر است",
        "PHONE_CODE_INVALID": "کد تأیید بله نادرست است",
        "PHONE_CODE_EXPIRED": "کد تأیید بله منقضی شده است",
    }
    return mapping.get(text, text)


async def click_approve(message, approve_label="تایید پرداخت"):
    """Press only the approve inline button on the admin's Bale message."""
    from virapay_engine import button_is_approve, iter_inline_buttons
    raw = getattr(message, "raw", None) or {}
    seen = []
    for label, data in iter_inline_buttons(raw):
        seen.append(label)
        if button_is_approve(label, approve_label):
            await message.click(data)
            return True, label
    return False, " | ".join(seen) if seen else "بدون دکمه"
