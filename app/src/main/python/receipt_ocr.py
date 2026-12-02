"""Turn OCR text from a bank-receipt photo into one deposit amount in rials.

The bot's own words are only a cross-check. If the photo does not yield one
amount, the result is None and a Persian reason — never a guessed figure.
The raw OCR text is not returned, so a log cannot echo an account number.
"""
import re

_DIGIT_MAP = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")
_BALANCE_WORDS = ("مانده", "موجودی", "balance", "قابل برداشت")
_UNIT_ONLY = {"تومان", "ریال", "irr", "rial", "toman"}
_MIN_RIAL = 10_000  # 1,000 toman; smaller tokens are noise on a receipt
_MAX_RIAL = 100_000_000_000

_NUM = re.compile(
    r"(?<![\d,])(?P<plus>\+)?\s*(?P<num>\d{1,3}(?:,\d{3})+|\d{4,12})(?![\d,])"
    r"\s*(?P<unit>تومان|ریال|irr|rial|toman)?",
    re.IGNORECASE,
)

# Stated amount in a bot message. Product prices written as «۲۰۰ هزارتومان» do not match.
_STATED = (
    (re.compile(r"مبلغ\s*پرداختی\s*[:：]?\s*[«\"'“”]?\s*([\d,]+)\s*تومان"), 10),
    (re.compile(r"به\s*مبلغ\s*[«\"'“”]?\s*([\d,]+)\s*تومان"), 10),
    (re.compile(r"مبلغ\s*[:：]\s*[«\"'“”]?\s*([\d,]+)\s*تومان"), 10),
    (re.compile(r"مبلغ\s*پرداختی\s*[:：]?\s*[«\"'“”]?\s*([\d,]+)\s*ریال"), 1),
    (re.compile(r"به\s*مبلغ\s*[«\"'“”]?\s*([\d,]+)\s*ریال"), 1),
    (re.compile(r"مبلغ\s*[:：]\s*[«\"'“”]?\s*([\d,]+)\s*ریال"), 1),
)


def normalize_receipt(text):
    raw = (text or "").translate(_DIGIT_MAP)
    for ch in ("\u200c", "\u200d", "\u200e", "\u200f", "\ufeff"):
        raw = raw.replace(ch, "")
    raw = raw.replace("ي", "ی").replace("ك", "ک")
    raw = raw.replace("٬", ",").replace("،", ",").replace("٫", ".")
    # 2.700.000 (dot as thousands) → 2,700,000. A real decimal such as 2.5 is left alone.
    raw = re.sub(r"(?<=\d)\.(?=\d{3}(?!\d))", ",", raw)
    return raw


def _compact(text):
    return "".join((text or "").split()).lower()


def _unique(values):
    found = []
    for value in values:
        if value not in found:
            found.append(value)
    return found


def stated_rials(text):
    """Rials explicitly written as مبلغ / به مبلغ in a bot message. May be empty."""
    norm = normalize_receipt(text)
    found = []
    occupied = []
    for pattern, scale in _STATED:
        for match in pattern.finditer(norm):
            span = match.span()
            if any(not (span[1] <= a or span[0] >= b) for a, b in occupied):
                continue
            raw = match.group(1).replace(",", "")
            if not raw.isdigit():
                continue
            toman_or_rial = int(raw)
            if toman_or_rial <= 0:
                continue
            rial = toman_or_rial * scale
            if rial < _MIN_RIAL or rial > _MAX_RIAL:
                continue
            occupied.append(span)
            found.append(rial)
    return found


def extract_stated_rial(text):
    """One stated amount, or None when the message has none or several that disagree."""
    found = _unique(stated_rials(text))
    if len(found) == 1:
        return found[0]
    return None


def _before_balance(line):
    cut = len(line)
    low = line.lower()
    for word in _BALANCE_WORDS:
        idx = low.find(word) if word.isascii() else line.find(word)
        if idx >= 0:
            cut = min(cut, idx)
    return line[:cut]


def _prepare_lines(text):
    raw_lines = [ln.strip() for ln in normalize_receipt(text).splitlines() if ln.strip()]
    merged = []
    index = 0
    while index < len(raw_lines):
        line = raw_lines[index]
        if index + 1 < len(raw_lines) and _compact(raw_lines[index + 1]) in _UNIT_ONLY:
            line = line + " " + raw_lines[index + 1].strip()
            index += 2
        else:
            index += 1
        merged.append(line)
    return merged


def _parse_part(text):
    """(clear_rials, ambiguous_values) from one OCR polarity."""
    clear = []
    ambiguous = []
    for line in _prepare_lines(text):
        kept = _before_balance(line).strip()
        if not kept:
            continue
        for match in _NUM.finditer(kept):
            raw = match.group("num").replace(",", "")
            if not raw.isdigit() or not (4 <= len(raw) <= 12):
                continue
            value = int(raw)
            if value <= 0:
                continue
            unit = (match.group("unit") or "").lower()
            plus = bool(match.group("plus"))
            if unit in ("تومان", "toman"):
                rial = value * 10
                if _MIN_RIAL <= rial <= _MAX_RIAL:
                    clear.append(rial)
            elif unit in ("ریال", "rial", "irr"):
                if _MIN_RIAL <= value <= _MAX_RIAL:
                    clear.append(value)
            elif plus:
                # A leading + is how the bank SMS writes a deposit, in rials.
                if _MIN_RIAL <= value <= _MAX_RIAL:
                    clear.append(value)
            elif len(raw) >= 5 and _MIN_RIAL <= value <= _MAX_RIAL:
                ambiguous.append(value)
    return _unique(clear), _unique(ambiguous)


def _context_match(ambiguous, context_rial):
    if not context_rial:
        return None
    hits = []
    for value in ambiguous:
        if value == context_rial or value * 10 == context_rial:
            hits.append(context_rial)
    hits = _unique(hits)
    if len(hits) == 1:
        return hits[0]
    return None


def _success_note(rial, context_rial):
    note = "مبلغ از روی عکس رسید: %s تومان (%s ریال)" % (f"{rial // 10:,}", f"{rial:,}")
    if context_rial:
        note += " و با مبلغ پیام یکی است"
    return note


def resolve_receipt_amount(ocr_text, context_text=None):
    """(rial, persian_note). rial is None when the payment must not be confirmed.

    ``ocr_text`` may contain two readings separated by a line ``---`` (a light
    and a dark rendering of the same photo). They must agree.
    ``context_text`` is nearby bot text used only to confirm the photo amount.
    """
    raw = (ocr_text or "").strip()
    if not raw:
        return None, "متن رسید خوانده نشد"
    parts = [part.strip() for part in raw.split("\n---\n") if part.strip()]
    if not parts:
        return None, "متن رسید خوانده نشد"

    clears = []
    ambiguous = []
    for part in parts:
        part_clear, part_ambiguous = _parse_part(part)
        if len(part_clear) > 1:
            return None, "مبلغ‌های متفاوت روی رسید خوانده شد و تأیید نشد"
        clears.extend(part_clear)
        ambiguous.extend(part_ambiguous)
    clears = _unique(clears)
    ambiguous = _unique(ambiguous)
    context_rial = extract_stated_rial(context_text)

    if len(clears) > 1:
        return None, "مبلغ‌های متفاوت روی رسید خوانده شد و تأیید نشد"
    if len(clears) == 1:
        rial = clears[0]
        if context_rial and context_rial != rial:
            return None, "مبلغ رسید %s تومان با مبلغ پیام %s تومان یکی نیست" % (
                f"{rial // 10:,}", f"{context_rial // 10:,}")
        return rial, _success_note(rial, context_rial)

    matched = _context_match(ambiguous, context_rial)
    if matched:
        return matched, _success_note(matched, context_rial)
    if ambiguous:
        return None, "واحد مبلغ (تومان یا ریال) در رسید مشخص نیست"
    return None, "مبلغ واریز در رسید پیدا نشد"
