"""Solar Hijri converter: known civil dates, leap years, Nowruz, Tehran offset.

No Android. Run:  python3 -m unittest discover -s tests -v
"""
import os, sys, unittest
from datetime import datetime, timezone

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import jalali as j  # noqa: E402

# Gregorian Y/M/D → Jalali Y/M/D. Includes Nowruz, leap Esfand, and the display example.
KNOWN = (
    (2026, 12, 5, 1405, 9, 14),
    (2026, 3, 21, 1405, 1, 1),
    (2026, 3, 20, 1404, 12, 29),
    (2025, 3, 21, 1404, 1, 1),
    (2025, 3, 20, 1403, 12, 30),
    (2024, 3, 20, 1403, 1, 1),
    (2024, 3, 19, 1402, 12, 29),
    (2023, 3, 21, 1402, 1, 1),
    (2020, 3, 20, 1399, 1, 1),
    (2020, 3, 19, 1398, 12, 29),
    (2020, 2, 29, 1398, 12, 10),
    (2016, 4, 11, 1395, 1, 23),
    (1970, 1, 1, 1348, 10, 11),
    (1979, 3, 21, 1358, 1, 1),
    (1996, 3, 20, 1375, 1, 1),
    (2000, 3, 20, 1379, 1, 1),
    (2026, 9, 22, 1405, 6, 31),
    (2026, 9, 23, 1405, 7, 1),
    (2026, 1, 1, 1404, 10, 11),
    (2025, 12, 31, 1404, 10, 10),
)
LEAPS = {1391, 1395, 1399, 1403, 1408}


class CivilDates(unittest.TestCase):
    def test_known_dates(self):
        for gy, gm, gd, jy, jm, jd in KNOWN:
            with self.subTest((gy, gm, gd)):
                self.assertEqual(j.to_jalali(gy, gm, gd), (jy, jm, jd))

    def test_leap_years_around_recent_nowruz(self):
        for y in range(1390, 1409):
            self.assertEqual(j.is_leap(y), y in LEAPS, y)

    def test_persian_stamp(self):
        self.assertEqual(j.format_date(2026, 12, 5), "۱۴۰۵/۰۹/۱۴")
        self.assertEqual(j.format_date(2026, 12, 5, persian=False), "1405/09/14")
        # 16:03 Tehran on that day = 12:33 UTC
        ts = datetime(2026, 12, 5, 12, 33, 0, tzinfo=timezone.utc).timestamp()
        self.assertEqual(j.format_datetime(ts), "۱۴۰۵/۰۹/۱۴ ۱۶:۰۳")
        self.assertEqual(j.format_datetime(ts, with_seconds=True), "۱۴۰۵/۰۹/۱۴ ۱۶:۰۳:۰۰")
        self.assertEqual(j.format_datetime(int(ts * 1000), persian=False), "1405/09/14 16:03")

    def test_tehran_nowruz_boundary(self):
        # 20 March 2026 20:29 UTC = 23:59 Tehran = last day of 1404.
        before = datetime(2026, 3, 20, 20, 29, 0, tzinfo=timezone.utc).timestamp()
        self.assertEqual(j.format_datetime(before), "۱۴۰۴/۱۲/۲۹ ۲۳:۵۹")
        # 20 March 2026 20:30 UTC = 00:00 Tehran on 21 March = Nowruz 1405.
        start = datetime(2026, 3, 20, 20, 30, 0, tzinfo=timezone.utc).timestamp()
        self.assertEqual(j.format_datetime(start), "۱۴۰۵/۰۱/۰۱ ۰۰:۰۰")


if __name__ == "__main__":
    unittest.main()
