"""Solar Hijri (جلالی) calendar for user-visible dates. Stdlib only.

Algorithm: Kazimierz M. Borkowski, «The Persian calendar for 3000 years» (1996),
the same one used by jalaali-js. Exact for Jalali years -61…3177.

Display times use Asia/Tehran. Stored timestamps, wire formats and SMS parsing
are not converted here.
"""
from datetime import datetime, timedelta, timezone

# Borkowski cycle-start years. The last value is a sentinel (one past the max year).
_BREAKS = (
    -61, 9, 38, 199, 426, 686, 756, 818, 1111, 1181, 1210,
    1635, 2060, 2097, 2192, 2262, 2324, 2394, 2456, 3178,
)

_FA_DIGITS = str.maketrans("0123456789", "۰۱۲۳۴۵۶۷۸۹")

# Iran has not observed daylight saving since 2022; the IANA zone is still used
# so historical summer dates (before 1401) keep the offset they actually had.
try:
    from zoneinfo import ZoneInfo
    TEHRAN = ZoneInfo("Asia/Tehran")
except Exception:  # pragma: no cover — Chaquopy without tzdata
    TEHRAN = timezone(timedelta(hours=3, minutes=30), name="Asia/Tehran")


def _div(a, b):
    """Truncation toward zero (same as the reference JS ``~~(a / b)``)."""
    if b == 0:
        raise ZeroDivisionError
    q, r = divmod(abs(int(a)), abs(int(b)))
    if (a < 0) ^ (b < 0):
        q = -q
    return q


def _mod(a, b):
    return a - _div(a, b) * b


def _g2d(gy, gm, gd):
    d = (
        _div((gy + _div(gm - 8, 6) + 100100) * 1461, 4)
        + _div(153 * _mod(gm + 9, 12) + 2, 5)
        + gd
        - 34840408
    )
    return d - _div(_div(gy + 100100 + _div(gm - 8, 6), 100) * 3, 4) + 752


def _d2g(jdn):
    j = 4 * jdn + 139361631
    j = j + _div(_div(4 * jdn + 183187720, 146097) * 3, 4) * 4 - 3908
    i = _div(_mod(j, 1461), 4) * 5 + 308
    gd = _div(_mod(i, 153), 5) + 1
    gm = _mod(_div(i, 153), 12) + 1
    gy = _div(j, 1461) - 100100 + _div(8 - gm, 6)
    return gy, gm, gd


def _jal_cal(jy):
    gy = jy + 621
    leap_j = -14
    jp = _BREAKS[0]
    jump = 0
    for jm in _BREAKS[1:]:
        jump = jm - jp
        if jy < jm:
            break
        leap_j = leap_j + _div(jump, 33) * 8 + _div(_mod(jump, 33), 4)
        jp = jm
    n = jy - jp
    leap_j = leap_j + _div(n, 33) * 8 + _div(_mod(n, 33) + 3, 4)
    if _mod(jump, 33) == 4 and jump - n == 4:
        leap_j += 1
    leap_g = _div(gy, 4) - _div((_div(gy, 100) + 1) * 3, 4) - 150
    march = 20 + leap_j - leap_g
    return gy, march, jump, n


def _years_since_leap(jump, n):
    adjusted = n
    if jump - n < 6:
        adjusted = n - jump + _div(jump + 4, 33) * 33
    leap = _mod(_mod(adjusted + 1, 33) - 1, 4)
    if leap == -1:
        leap = 4
    return leap


def to_jalali(gy, gm, gd):
    """Gregorian (year, month, day) → Jalali (year, month, day)."""
    jdn = _g2d(int(gy), int(gm), int(gd))
    gy2, _, _ = _d2g(jdn)
    jy = gy2 - 621
    gy_r, march, jump, n = _jal_cal(jy)
    since_leap = _years_since_leap(jump, n)
    k = jdn - _g2d(gy_r, 3, march)
    if k >= 0:
        if k <= 185:
            return jy, 1 + _div(k, 31), _mod(k, 31) + 1
        k -= 186
    else:
        jy -= 1
        k += 179
        if since_leap == 1:
            k += 1
    return jy, 7 + _div(k, 30), _mod(k, 30) + 1


def is_leap(jy):
    """True when Jalali year `jy` has 30 days in Esfand."""
    _, _, jump, n = _jal_cal(int(jy))
    return _years_since_leap(jump, n) == 0


def persian_digits(text):
    return str(text).translate(_FA_DIGITS)


def _stamp(year, month, day, hour, minute, second=None):
    if second is None:
        return "%04d/%02d/%02d %02d:%02d" % (year, month, day, hour, minute)
    return "%04d/%02d/%02d %02d:%02d:%02d" % (year, month, day, hour, minute, second)


def format_date(gy, gm, gd, persian=True):
    """A Jalali calendar date `YYYY/MM/DD` from a Gregorian civil date."""
    jy, jm, jd = to_jalali(gy, gm, gd)
    text = "%04d/%02d/%02d" % (jy, jm, jd)
    return persian_digits(text) if persian else text


def format_datetime(epoch, with_seconds=False, persian=True, tz=None):
    """Jalali date and time in Asia/Tehran from a Unix timestamp (seconds or milliseconds)."""
    ts = float(epoch)
    if ts > 1e11:  # milliseconds, like Android System.currentTimeMillis
        ts = ts / 1000.0
    zone = tz or TEHRAN
    local = datetime.fromtimestamp(ts, tz=timezone.utc).astimezone(zone)
    jy, jm, jd = to_jalali(local.year, local.month, local.day)
    text = _stamp(jy, jm, jd, local.hour, local.minute, local.second if with_seconds else None)
    return persian_digits(text) if persian else text
