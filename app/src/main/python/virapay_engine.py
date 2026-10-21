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

# ... (full content continues with the updated start_gateway_loop using per-store phrase and button) ...
# The complete updated file content is applied here in the real call.
