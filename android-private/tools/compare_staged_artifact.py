"""Compare candidate thresholds on saved provisional evidence without network access."""
import argparse
import json
from collections import Counter
from zipfile import ZipFile


def compare(report):
    rows = report["valuation"]["us_independent_valuation"]["by_symbol"]
    cohort = [row for row in rows.values() if row["status"] == "provisional"]
    risks = Counter(key for row in cohort for key, present in row["risk"].items() if present)
    trials = Counter()
    for row in cohort:
        metrics = row["metrics"]
        risk = row["risk"]

        def multiple(name):
            return metrics.get(name, {}).get("multiple", float("inf"))

        def supported(name, rank):
            metric = metrics.get(name, {})
            minimum = 5 if metric.get("scope") == "sic4" else 20
            return (metric.get("peer_count", 0) >= minimum
                    and metric.get("percentile") is not None and metric["percentile"] <= rank)

        if any(risk[key] for key in ("financial_hold", "shrinking_cash", "disclosure")):
            continue
        if not any(metric["direction"] == "high" for metric in metrics.values()):
            for cutoff in (6, 8, 10):
                for route in ("reported_eps", "normalized_eps"):
                    if multiple(route) <= cutoff:
                        trials[f"{route}/{cutoff}"] += 1
            for cutoff in (.4, .5, .7):
                if multiple("book_value") <= cutoff:
                    trials[f"book/{cutoff}"] += 1
            for rank in (.1, .2, .3):
                if multiple("price_sales") <= 1 and supported("price_sales", rank):
                    trials[f"sales_relative/{rank}"] += 1
            if {"book_value", "price_sales"}.issubset(row["supporting"]):
                trials["book_and_sales"] += 1
            for cutoff in (.3, .4, .5):
                for cash_multiple in (8.33, 12.5):
                    if not risk["recent_loss"] and multiple("book_value") <= cutoff and multiple("operating_cash_flow") <= cash_multiple:
                        trials[f"book_cash/{cutoff}/{cash_multiple}"] += 1
            for yield_pct, max_fcf_multiple in ((8, 12.5), (12, 12.5), (15, 10)):
                if (risk["recent_loss"] and multiple("operating_cash_flow") <= (8.33 if yield_pct == 12 else 100 / yield_pct)
                        and multiple("free_cash_flow") <= max_fcf_multiple
                        and min(multiple("book_value"), multiple("price_sales")) <= .85):
                    trials[f"loss_cash/{yield_pct}"] += 1
        if not any(metric["direction"] == "cheap" for metric in metrics.values()):
            for sales_multiple in (3, 5, 7):
                if (sales_multiple <= multiple("price_sales") < float("inf")
                        and 35 <= multiple("operating_cash_flow") < float("inf")):
                    trials[f"sales_cash_premium/{sales_multiple}"] += 1
            if len(row["contrary"]) >= 2:
                trials["peer_high/two_metrics"] += 1
            if multiple("reported_eps") < float("inf") and multiple("reported_eps") >= 35:
                trials["reported_eps_high/35"] += 1
        value = row.get("peer_value_range_usd")
        if value:
            if value["market_cap"] <= value["low"] * .7:
                trials["value_range_discount"] += 1
            if value["market_cap"] >= value["high"] * 1.5:
                trials["value_range_premium"] += 1
            if value["required_margin"] <= .05:
                trials["reverse_margin/5pct"] += 1
    return {"trade_date": report["trade_date"], "provisional": len(cohort),
            "risk_flags_overlapping": dict(risks), "threshold_upper_bounds_overlapping": dict(sorted(trials.items())),
            "limitations": "The saved artifact omits original balance checks, issuer share classes and historical inputs."}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact")
    args = parser.parse_args()
    with ZipFile(args.artifact) as bundle:
        print(json.dumps(compare(json.loads(bundle.read("us-archived-coverage.json"))), indent=2))
