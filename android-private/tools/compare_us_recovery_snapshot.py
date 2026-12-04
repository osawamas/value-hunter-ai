"""Compare recovery leads supported by the saved audit, without refreshing prices."""
import argparse
import json
from zipfile import ZipFile


def compare(valuation):
    audit = valuation["us_independent_valuation"]["by_symbol"]
    cohort = {symbol: row for symbol, row in audit.items()
              if row["status"] == "provisional" and
              (row["risk"]["recent_loss"] or row["risk"]["negative_equity"])}
    leads = {name: set() for name in ("historical_earnings_multiple",
                                     "asset_discount", "business_value_discount", "cash_generation")}
    business_premiums = set()
    for symbol, row in cohort.items():
        metrics = row["metrics"]

        def within(name, maximum):
            value = metrics.get(name, {}).get("multiple")
            return value is not None and 0 < value <= maximum

        if within("normalized_eps", 6):
            leads["historical_earnings_multiple"].add(symbol)
        if within("book_value", .30) or within("net_cash_floor", .75):
            leads["asset_discount"].add(symbol)
        if within("free_cash_flow", 8) and within("operating_cash_flow", 8.33):
            leads["cash_generation"].add(symbol)
        value = row.get("peer_value_range_usd")
        if value and 0 < value["low"] and value["high"] <= value["low"] * 6:
            if value["market_cap"] <= .7 * value["low"]:
                leads["business_value_discount"].add(symbol)
            if value["market_cap"] >= 1.5 * value["high"]:
                business_premiums.add(symbol)
    combined = set().union(*leads.values())
    return {"recorded_nonpositive_provisionals": len(cohort),
            "research_leads": {name: len(symbols) for name, symbols in leads.items()},
            "business_value_premium_leads": len(business_premiums),
            "union": len(combined),
            "symbols": sorted(combined),
            "appearing_in_multiple_routes": sum(sum(symbol in s for s in leads.values()) > 1 for symbol in combined),
            "unavailable_comparisons": ["loss trend", "financial improvement over time",
                                        "historical price and financial divergence"],
            "not_measured": ["new formal decisions", "new estimated candidates", "new notification deliveries"],
            "limitation": "The snapshot contains ratios but not fiscal series, per-symbol quotes and FX, or device notification history."}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact")
    args = parser.parse_args()
    with ZipFile(args.artifact) as bundle:
        report = json.loads(bundle.read("us-archived-coverage.json"))
    print(json.dumps(compare(report["valuation"]), indent=2))
