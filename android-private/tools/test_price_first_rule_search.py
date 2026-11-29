from datetime import date, timedelta
import unittest
from price_first_rule_search import RuleSearch, BroadRuleSearch, broad_features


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


    def test_broad_patterns_do_not_require_shock(self):
        engine = BroadRuleSearch(date(2026, 11, 30))
        self.assertEqual(engine.rules, BroadRuleSearch(date(2026, 11, 30)).rules)
        self.assertEqual(len(set(engine.rules)), 100)
        day = engine.cutoff - timedelta(days=100)
        for _ in range(100):
            engine.observe_pattern(day, day+timedelta(days=1), day+timedelta(days=30),
                                   (-5, 45, 2, 1, -30), 3, False)
        report = engine.report()
        self.assertTrue(report["families"]["stagnation"]["selected"])
        self.assertFalse(report["families"]["steady_strength"]["selected"])
        day = engine.cutoff
        engine.observe_pattern(day, day+timedelta(days=1), day+timedelta(days=30),
                               (-5, 45, 2, 1, -30), -3, True)
        after = engine.report()
        self.assertEqual(report["families"]["stagnation"]["selected"][0]["rule"],
                         after["families"]["stagnation"]["selected"][0]["rule"])
        self.assertEqual(after["families"]["stagnation"]["selected"][0]["test"]["windows"], 1)

    def test_broad_features_require_complete_positive_history(self):
        self.assertEqual(broad_features([100]*252, [100]*252), (0,0,0,0,0))
        self.assertIsNone(broad_features([100]*251, [100]*252))
        self.assertIsNone(broad_features([100]*251+[0], [100]*252))
