"""Research only: bounded rule search, never promotes a live alert."""
from collections import Counter
from datetime import timedelta
from itertools import product
from random import Random


class RuleSearch:
    def __init__(self, day, seed=20261130):
        self.cutoff = day - timedelta(days=365)
        # Thresholds are percentage points; same seed gives reproducible trials.
        pool = list(product((4, 6, 8, 10, 12), (8, 12, 15, 20, 25),
                            (0, 3, 5, 8), (0, 3, 5, 7)))
        self.rules = [(8, 15, 0, 0)] + Random(seed).sample(
            [rule for rule in pool if rule != (8, 15, 0, 0)], 99)
        self.train = [Counter() for _ in self.rules]
        self.test = [Counter() for _ in self.rules]
        self.baseline = {"train": Counter(), "test": Counter()}
        self.seed = seed

    @staticmethod
    def record(counter, excess, loss):
        counter["n"] += 1
        counter["beat"] += excess > 0
        counter["loss"] += loss
        counter["excess_sum"] += excess

    def observe(self, signal_day, entry_day, exit_day, one, five, lag, normal, excess, loss):
        # Purge training labels which overlap the holdout. Entry is next session,
        # never the same close used to generate the signal.
        if not signal_day < entry_day < exit_day:
            return
        if exit_day < self.cutoff:
            rows, label = self.train, "train"
        elif signal_day >= self.cutoff:
            rows, label = self.test, "test"
        else:
            return
        self.record(self.baseline[label], excess, loss)
        # All values here are percentage points. normal is prior absolute median.
        if one > -4 and five > -8:
            return
        for i, (daily, weekly, relative, volatility) in enumerate(self.rules):
            if one > -daily and five > -weekly:
                continue
            if relative and lag > -relative:
                continue
            if volatility and (normal is None or one > -max(4, normal * volatility)):
                continue
            self.record(rows[i], excess, loss)

    @staticmethod
    def summary(row):
        n = row["n"]
        return {"windows": n, "beat_fraction": row["beat"]/n if n else None,
                "loss_fraction": row["loss"]/n if n else None,
                "mean_excess_pct": row["excess_sum"]/n if n else None}

    def report(self):
        # Pick solely on training; no holdout-based selection. Minimum count
        # avoids rewarding one lucky observation; not a statistical guarantee.
        eligible = [i for i, row in enumerate(self.train) if row["n"] >= 100]
        selected = sorted(eligible, key=lambda i: (
            self.train[i]["excess_sum"]/self.train[i]["n"], -i), reverse=True)[:3]
        return {"mode": "shadow_research", "seed": self.seed, "rules": len(self.rules),
                "holdout_start": self.cutoff.isoformat(), "minimum_training_windows": 100,
                "baseline": {k: self.summary(v) for k, v in self.baseline.items()},
                "fixed": {"rule": self.rules[0], "train": self.summary(self.train[0]),
                          "test": self.summary(self.test[0])},
                "selected": [{"rule": self.rules[i], "train": self.summary(self.train[i]),
                              "test": self.summary(self.test[i])} for i in selected],
                "limitations": ["current listing universe", "split-adjusted price returns only",
                                "no costs or liquidity execution model", "no automatic adoption"]}
