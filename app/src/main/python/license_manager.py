"""Same-amount license payments are not auto-confirmed.

ViraPay Pro is the shop. When more than one license order is open for the same
amount, this asks the manager's backup bot (Telegram and Bale). A tap there
settles exactly one order. The signed result is the offline timed license.
"""
import json
import os
import threading
import urllib.error
import urllib.request

LICENSE_SHOP_ID = "virapay-license"
_HEX = set("0123456789abcdef")
_BASES = {
    "telegram": "https://api.telegram.org/bot",
    "bale": "https://tapi.bale.ai/bot",
}


def _callback_action(data):
    text = str(data or "")
    if text.startswith("rej:"):
        order_id = callback_order("lic:" + text[4:])
        return ("reject", order_id) if order_id else (None, None)
    order_id = callback_order(text)
    return ("approve", order_id) if order_id else (None, None)


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def settle_url(api_url):
    url = (api_url or "").strip()
    if url.endswith("/hook/"):
        return url[:-6] + "/settle"
    if url.endswith("/hook"):
        return url[:-5] + "/settle"
    return url.rstrip("/") + "/settle"


def callback_order(data):
    """lic:<16 hex> or None. Telegram allows 64 bytes; this stays well under."""
    text = str(data or "")
    if not text.startswith("lic:") or len(text) != 20:
        return None
    order_id = text[4:]
    if any(c not in _HEX for c in order_id):
        return None
    return order_id


def review_text(rial, waiting=False):
    amount = f"{int(rial):,}"
    if waiting:
        return (
            "سفارش لایسنس %s ریال خودکار تأیید نشد و در انتظار بررسی ماند.\n"
            "اگر رسید را دیدید تأیید کنید، وگرنه رد کنید. این سفارش خودبه‌خود باطل نمی‌شود."
        ) % amount
    return (
        "واریز لایسنس با مبلغ %s ریال به بیش از یک سفارش باز می‌خورد.\n"
        "یکی را تأیید کنید یا رد کنید. سفارش باطل نمی‌شود."
    ) % amount


def review_keyboard(orders):
    rows = []
    for order in orders or []:
        if not isinstance(order, dict):
            continue
        order_id = callback_order("lic:" + str(order.get("id") or ""))
        if not order_id:
            continue
        try:
            months = int(order.get("months") or 0)
        except (TypeError, ValueError):
            months = 0
        device = str(order.get("device") or "")[:8]
        label = "%d ماه · %s" % (months, device)
        rows.append([
            {"text": "تأیید " + label, "callback_data": "lic:" + order_id},
            {"text": "رد " + label, "callback_data": "rej:" + order_id},
        ])
    return {"inline_keyboard": rows}


def _origin(url):
    import urllib.parse
    parts = urllib.parse.urlsplit(url or "")
    return urllib.parse.urlunsplit((parts.scheme, parts.netloc, "", "", ""))


def beside(url, leaf):
    base = (url or "").strip().rstrip("/")
    if base.endswith("/hook") or base.endswith("/settle"):
        base = base.rsplit("/", 1)[0]
    return base + "/" + leaf


class ManagerDesk:
    """Remembers manager chats and open collisions. Network stays behind urlopen so tests inject it."""

    def __init__(self, work_dir, log, urlopen=None):
        self.path = os.path.join(work_dir, "license_manager.json")
        self.log = log
        self._urlopen = urlopen or urllib.request.build_opener(_NoRedirect).open
        self._lock = threading.Lock()
        self._state = self._load()

    def _load(self):
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                data = json.load(f)
            if isinstance(data, dict):
                data.setdefault("chats", {})
                data.setdefault("offsets", {})
                data.setdefault("pending", {})
                data.setdefault("told", [])
                return data
        except Exception:
            pass
        return {"chats": {}, "offsets": {}, "pending": {}, "told": []}

    def _save(self):
        tmp = self.path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(self._state, f, ensure_ascii=False)
        os.replace(tmp, self.path)

    def attach(self, api_url, token, activity=None):
        self._hook = (api_url or "").strip()
        self._shop = (token or "").strip()
        if activity is not None:
            self._activity = activity

    def set_archive(self, channels):
        self._archive = channels if isinstance(channels, dict) else {}

    def archive(self, device, months, token, order_id=""):
        """A license that was just signed, automatic or by the manager, goes to the private channels."""
        device = str(device or "").strip().lower()
        token = str(token or "").strip()
        if len(device) != 64 or "." not in token:
            return
        key = str(order_id or token[:40])
        with self._lock:
            done = list(self._state.get("archived") or [])
            if key in done:
                return
            done.append(key)
            self._state["archived"] = done[-80:]
            self._save()
        text = "لایسنس ویراپی\nمدت: %s ماه\nکد گوشی:\n%s\nکد لایسنس:\n%s" % (int(months or 0), device, token)
        channels = getattr(self, "_archive", None) or {}
        sent = False
        for which, tok_key, chat_key in (
            ("telegram", "tg", "tg_chat"),
            ("bale", "bale", "bale_chat"),
        ):
            bot = str(channels.get(tok_key) or "").strip()
            chat = str(channels.get(chat_key) or "").strip()
            if not bot or not chat:
                continue
            status, _body = self._api(which, bot, "sendMessage", {"chat_id": chat, "text": text[:3500]})
            if status == 200:
                sent = True
        if sent:
            self.log("🟢 لایسنس خودکار به کانال بایگانی فرستاده شد")
        else:
            self.log("⚠️ لایسنس ساخته شد، ولی به کانال بایگانی نرسید")

    def note_review(self, settle, token, bots, rial, occurred_at, sms_id, orders, kind="clash"):
        sms_id = str(sms_id or "")
        if not sms_id or not settle or not token:
            return
        with self._lock:
            row = self._state["pending"].get(sms_id)
            if row is None:
                row = {
                    "settle": settle,
                    "token": token,
                    "rial": int(rial or 0),
                    "occurred_at": int(occurred_at or 0),
                    "orders": [o for o in (orders or []) if isinstance(o, dict) and callback_order("lic:" + str(o.get("id") or ""))],
                    "sent": {},
                    "quiet": False,
                    "kind": kind,
                }
                self._state["pending"][sms_id] = row
            row["bots"] = {k: v for k, v in (bots or {}).items() if v}
            self._save()
        self._send_locked(sms_id)

    def _pull(self, bots):
        hook = getattr(self, "_hook", "")
        token = getattr(self, "_shop", "")
        if not hook or not token:
            return
        status, body = self._get_json(beside(hook, "queue"), token)
        orders = body.get("orders") if status == 200 and isinstance(body, dict) else []
        with self._lock:
            told = set(self._state.get("told") or [])
        for order in orders or []:
            if not isinstance(order, dict):
                continue
            oid = str(order.get("id") or "")
            if not oid or oid in told:
                continue
            self.note_review(
                beside(hook, "settle"), token, bots, int(order.get("rial") or 0),
                int(order.get("created_at") or 0), "q-" + oid, [order], kind="wait",
            )
            with self._lock:
                told.add(oid)
                self._state.setdefault("told", []).append(oid)
                self._save()
        origin = _origin(hook)
        status, body = self._get_json(origin + "/support/inbox", token)
        messages = body.get("messages") if status == 200 and isinstance(body, dict) else []
        acked = []
        for msg in messages or []:
            if not isinstance(msg, dict) or int(msg.get("delivered") or 0):
                continue
            with self._lock:
                chats = dict(self._state.get("chats") or {})
            if not any(chats.get(w) for w in (bots or {})):
                break
            text = "پیام %s\n%s\n%s" % (msg.get("ticket") or "", msg.get("license_note") or "", msg.get("text") or "")
            if msg.get("filename"):
                text += "\nپیوست: " + str(msg.get("filename"))
            sent = False
            for which, bot_token in (bots or {}).items():
                chat = chats.get(which)
                if not chat or not bot_token:
                    continue
                st, _ignored = self._api(which, bot_token, "sendMessage", {"chat_id": chat, "text": text[:3500]})
                if st == 200:
                    sent = True
            if sent and msg.get("id") is not None:
                acked.append(msg.get("id"))
        if acked:
            self._post_json(origin + "/support/ack", token, {"ids": acked})

    def poll(self, bots):
        """Short-poll each backup bot once. bots is {telegram: token, bale: token}."""
        self._pull(bots)
        for which, token in (bots or {}).items():
            token = (token or "").strip()
            if which not in _BASES or not token:
                continue
            with self._lock:
                offset = int(self._state["offsets"].get(which) or 0)
            updates = self._get_updates(which, token, offset)
            if updates is None:
                continue
            with self._lock:
                for update in updates:
                    try:
                        uid = int(update.get("update_id"))
                    except (TypeError, ValueError, AttributeError):
                        continue
                    self._state["offsets"][which] = max(int(self._state["offsets"].get(which) or 0), uid + 1)
                    self._on_update_locked(which, token, update)
                self._save()
                for sms_id in list(self._state["pending"]):
                    self._send_locked(sms_id)

    def _send_locked(self, sms_id):
        row = self._state["pending"].get(sms_id)
        if not row:
            return
        bots = row.get("bots") or {}
        text = review_text(row.get("rial") or 0, waiting=row.get("kind") == "wait")
        keyboard = review_keyboard(row.get("orders") or [])
        if not keyboard["inline_keyboard"]:
            return
        sent_any = False
        for which, token in bots.items():
            chat = self._state["chats"].get(which)
            if not token or not chat or row.get("sent", {}).get(which):
                continue
            status, _body = self._api(which, token, "sendMessage", {
                "chat_id": chat,
                "text": text,
                "reply_markup": keyboard,
            })
            if status == 200:
                row.setdefault("sent", {})[which] = True
                sent_any = True
        if sent_any:
            self.log("🟡 لایسنس: واریز هم‌مبلغ برای تأیید به ربات مدیر فرستاده شد")
            self._save()
            return
        if not row.get("quiet") and not any(self._state["chats"].get(w) for w in bots):
            row["quiet"] = True
            self._save()
            self.log("🟡 لایسنس: ربات مدیر هنوز /start نشده است. در تلگرام یا بله به ربات پشتیبان /start بفرستید.")

    def _on_update_locked(self, which, token, update):
        message = update.get("message") or {}
        if message:
            chat = (message.get("chat") or {})
            if chat.get("type") in (None, "", "private") and chat.get("id") is not None:
                text = str(message.get("text") or "").strip()
                if text == "/start" or text.startswith("/start "):
                    self._state["chats"][which] = chat.get("id")
                    self.log("🟢 ربات مدیر %s وصل شد" % ("تلگرام" if which == "telegram" else "بله"))
        query = update.get("callback_query") or {}
        action, order_id = _callback_action(query.get("data"))
        if not order_id:
            return
        qid = query.get("id")
        found = None
        for sms_id, row in self._state["pending"].items():
            if any(str(o.get("id")) == order_id for o in row.get("orders") or []):
                found = (sms_id, row)
                break
        if found is None:
            self._answer(which, token, qid, "این مورد دیگر باز نیست")
            return
        sms_id, row = found
        if action == "reject":
            status, body = self._post_settle(beside(row.get("settle") or "", "reject"), row.get("token"), {
                "order_id": order_id,
            })
            if status == 200 and isinstance(body, dict) and body.get("result") == "rejected":
                self._state["pending"].pop(sms_id, None)
                self._answer(which, token, qid, "سفارش رد شد")
                self.log("🟡 لایسنس: مدیر یک سفارش را رد کرد")
            else:
                self._answer(which, token, qid, "رد نشد. دوباره بزنید")
            return
        status, body = self._post_settle(row.get("settle"), row.get("token"), {
            "order_id": order_id,
            "sms_id": sms_id,
            "occurred_at": int(row.get("occurred_at") or 0),
        })
        if status == 200 and isinstance(body, dict) and body.get("result") == "confirmed":
            self._state["pending"].pop(sms_id, None)
            self.archive(body.get("device"), body.get("months"), body.get("token"), order_id)
            self._answer(which, token, qid, "لایسنس این سفارش ثبت شد")
            self.log("✅ لایسنس: مدیر یکی از سفارش‌های هم‌مبلغ را تأیید کرد")
        elif status == 409:
            self._answer(which, token, qid, "این واریز قبلاً ثبت شده است")
        else:
            self._answer(which, token, qid, "تأیید نشد. دوباره بزنید")

    def _answer(self, which, token, qid, text):
        if not qid:
            return
        self._api(which, token, "answerCallbackQuery", {"callback_query_id": qid, "text": text})

    def _get_updates(self, which, token, offset):
        payload = {"timeout": 0}
        if offset:
            payload["offset"] = offset
        status, body = self._api(which, token, "getUpdates", payload)
        if status != 200 or not isinstance(body, dict):
            return None
        result = body.get("result")
        return result if isinstance(result, list) else []

    def _api(self, which, token, method, payload):
        base = _BASES.get(which)
        if not base or not token:
            return None, None
        url = base + token + "/" + method
        return self._post_json(url, None, payload)

    def _post_settle(self, url, token, payload):
        if str(url or "").startswith("local:"):
            if str(url).endswith("/reject"):
                return 200, {"ok": True, "result": "rejected"}
            activity = getattr(self, "_activity", None)
            if activity is None:
                return 0, None
            try:
                raw = activity.confirmLicense(
                    str((payload or {}).get("order_id") or ""),
                    str((payload or {}).get("sms_id") or ""),
                    str(int((payload or {}).get("occurred_at") or 0)),
                )
                body = json.loads(str(raw))
                return (200 if body.get("ok") else 409), body
            except Exception:
                return 0, None
        if not url or not token:
            return None, None
        return self._post_json(url, token, payload)

    def _post_json(self, url, bearer, payload):
        data = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        headers = {
            "Content-Type": "application/json; charset=utf-8",
            "Accept": "application/json",
            "User-Agent": "ViraPay",
        }
        if bearer:
            headers["Authorization"] = "Bearer " + bearer
        req = urllib.request.Request(url, data=data, headers=headers, method="POST")
        try:
            with self._urlopen(req, timeout=15) as resp:
                status = int(getattr(resp, "status", None) or getattr(resp, "code", None) or 0)
                raw = resp.read(65536)
        except urllib.error.HTTPError as exc:
            status = int(exc.code)
            try:
                raw = exc.read(65536)
            except Exception:
                raw = b""
        except Exception:
            return None, None
        try:
            body = json.loads((raw or b"").decode("utf-8", "replace") or "null")
        except Exception:
            body = None
        return status, body if isinstance(body, dict) else None

    def _get_json(self, url, bearer):
        if not url or not bearer:
            return None, None
        req = urllib.request.Request(url, headers={
            "Accept": "application/json",
            "Authorization": "Bearer " + bearer,
            "User-Agent": "ViraPay",
        }, method="GET")
        try:
            with self._urlopen(req, timeout=15) as resp:
                status = int(getattr(resp, "status", None) or getattr(resp, "code", None) or 0)
                raw = resp.read(65536)
        except urllib.error.HTTPError as exc:
            return int(exc.code), None
        except Exception:
            return None, None
        try:
            body = json.loads((raw or b"").decode("utf-8", "replace") or "null")
        except Exception:
            body = None
        return status, body if isinstance(body, dict) else None
