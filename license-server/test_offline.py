"""Canonical offline license bytes. No private.pem required."""
import unittest

from issue_offline import canonical


class OfflineCanonicalTest(unittest.TestCase):
    def test_sorted_compact_json(self):
        device = "ab" * 32
        self.assertEqual(
            canonical(device, 1893456000),
            b'{"dev":"%s","exp":1893456000,"v":2}' % device.encode(),
        )

    def test_rejects_a_short_or_uppercase_device(self):
        with self.assertRaises(ValueError):
            canonical("ab", 10)
        with self.assertRaises(ValueError):
            canonical("AB" * 32, 10)
        with self.assertRaises(ValueError):
            canonical("ab" * 32, 0)


if __name__ == "__main__":
    unittest.main()
