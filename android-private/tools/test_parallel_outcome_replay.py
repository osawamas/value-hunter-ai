from datetime import date
from decimal import Decimal
import unittest

from parallel_outcome_replay import compare


class ParallelOutcomeReplayTest(unittest.TestCase):
    def test_same_sessions_excess_drawdown_and_missing_coverage(self):
        days = [date(2026, 11, day) for day in (25, 26, 27)]
        quotes = {
            "IDX": dict(zip(days, map(Decimal, (100, 102, 105)))),
            "A": dict(zip(days, map(Decimal, (100, 80, 110)))),
            "B": dict(zip(days[::2], map(Decimal, (100, 130)))),
        }
        result = compare({"A": {"WEIGHTED": [1]}, "B": {"WEIGHTED": [2], "CONSENSUS": [1]}},
                         quotes, days[0], "IDX", 2)["models"]
        self.assertEqual(result["WEIGHTED"]["missing"], 1)
        self.assertEqual(result["WEIGHTED"]["mean_excess_return"], "0.05")
        self.assertEqual(result["WEIGHTED"]["worst_drawdown"], "-0.2")
        self.assertEqual(result["WEIGHTED"]["positive_rate"], "1")
        self.assertIsNone(result["CONSENSUS"]["mean_excess_return"])
        self.assertEqual(compare({}, quotes, days[2], "IDX", 2)["status"],
                         "benchmark_window_not_available")
