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


class BroadRuleSearch(RuleSearch):
    """Independent non-acute price-pattern research, with unchanged time split."""
    def __init__(self, day, seed=20261130):
        super().__init__(day, seed)
        pool = list(product(("stagnation", "recovery", "relative_lag", "steady_strength"),
                            (10, 20, 30, 40), (5, 10, 15, 20), (5, 10, 15, 20)))
        self.rules = Random(seed + 1).sample(pool, 100)
        self.train = [Counter() for _ in self.rules]
        self.test = [Counter() for _ in self.rules]

    def observe_pattern(self, signal_day, entry_day, exit_day, features, excess, loss):
        if not signal_day < entry_day < exit_day:
            return
        if exit_day < self.cutoff:
            rows, label = self.train, "train"
        elif signal_day >= self.cutoff:
            rows, label = self.test, "test"
        else:
            return
        self.record(self.baseline[label], excess, loss)
        annual, drawdown, rebound, recent, lag = features
        for i, (family, a, b, c) in enumerate(self.rules):
            if family == "stagnation":
                matched = drawdown >= a and abs(recent) <= b and rebound <= c
            elif family == "recovery":
                matched = drawdown >= a and rebound >= b and 0 < recent <= c
            elif family == "relative_lag":
                matched = lag <= -a and annual >= -b and abs(recent) <= c
            else:
                matched = annual >= a and drawdown <= b and 0 <= recent <= c
            if matched:
                self.record(rows[i], excess, loss)

    def report(self):
        result = super().report()
        result.pop("fixed")
        result["families"] = {}
        for family in ("stagnation", "recovery", "relative_lag", "steady_strength"):
            indices = [i for i, rule in enumerate(self.rules) if rule[0] == family]
            eligible = [i for i in indices if self.train[i]["n"] >= 100]
            best = sorted(eligible, key=lambda i: (self.train[i]["excess_sum"]/self.train[i]["n"], -i),
                          reverse=True)[:1]
            result["families"][family] = {"trials": len(indices), "selected": [
                {"rule": self.rules[i], "train": self.summary(self.train[i]),
                 "test": self.summary(self.test[i])} for i in best]}
        return result


def broad_features(prices, benchmark):
    """252 matched pre-signal sessions; no future observations or finance assumptions."""
    from math import isfinite
    if len(prices) != 252 or len(benchmark) != 252:
        return None
    if any(not isfinite(float(p)) or p <= 0 for p in (*prices, *benchmark)):
        return None
    close = prices[-1]
    annual = float(close / prices[0] - 1) * 100
    drawdown = float(1 - close / max(prices)) * 100
    rebound = float(close / min(prices[-63:]) - 1) * 100
    recent = float(close / prices[-21] - 1) * 100
    lag = annual - float(benchmark[-1] / benchmark[0] - 1) * 100
    return annual, drawdown, rebound, recent, lag
