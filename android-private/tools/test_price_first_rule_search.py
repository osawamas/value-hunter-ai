from datetime import date, timedelta
import unittest
from price_first_rule_search import RuleSearch


class RuleSearchTest(unittest.TestCase):
    def test_seed_and_training_only_selection(self):
        engine = RuleSearch(date(2026, 11, 30))
        self.assertEqual(engine.rules, RuleSearch(date(2026, 11, 30)).rules)
        self.assertEqual(len(set(engine.rules)), 100)
        day = engine.cutoff - timedelta(days=100)
        for _ in range(100):
            engine.observe(day, day+timedelta(days=1), day+timedelta(days=30),
                           -12, -20, -10, 1, 5, False)
        before = engine.report()
        self.assertEqual(len(before["selected"]), 3)
        # Crossing the holdout boundary is excluded.
        engine.observe(engine.cutoff-timedelta(days=2), engine.cutoff-timedelta(days=1),
                       engine.cutoff+timedelta(days=30), -12,-20,-10,1,100,False)
        self.assertEqual(engine.report(), before)
        day = engine.cutoff
        engine.observe(day, day+timedelta(days=1), day+timedelta(days=30),
                       -12,-20,-10,1,-10,True)
        after = engine.report()
        self.assertEqual([x["rule"] for x in before["selected"]], [x["rule"] for x in after["selected"]])
        self.assertEqual(after["baseline"]["test"]["windows"], 1)
        self.assertEqual(after["fixed"]["test"]["loss_fraction"], 1)
