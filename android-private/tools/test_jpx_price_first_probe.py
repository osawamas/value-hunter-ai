from decimal import Decimal
import unittest
from jpx_price_first_probe import classify


class JpxPriceFirstTest(unittest.TestCase):
    def test_only_comparable_afternoon_closes_and_no_rights_events(self):
        stocks = {code: "prime" for code in ("1001", "1002", "1003", "1004", "1005")}
        prior = {code: (None, Decimal("100")) for code in stocks}
        latest = {
            "1001": (None, Decimal("92")),
            "1002": (None, Decimal("50")),
            "1003": (Decimal("90"), None),
            "1004": (None, Decimal("99")),
        }
        result = classify(stocks, prior, latest, {"1002"})
        self.assertEqual(result["scope"], 5)
        self.assertEqual(result["assessable"], 2)
        self.assertEqual(result["event_excluded"], 1)
        self.assertEqual(result["candidates"], 1)
        self.assertEqual(set(result["by_code"]), {"1001"})
