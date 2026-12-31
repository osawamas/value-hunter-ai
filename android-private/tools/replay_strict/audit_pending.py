"""Read a matched real-data replay and screen held tickers without changing ratings."""
import argparse
from collections import Counter
import csv
import json
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("comparison", type=argparse.FileType())
    parser.add_argument("sample", type=argparse.FileType())
    args = parser.parse_args()
    comparison = json.load(args.comparison)
    sample = json.load(args.sample)
    keys = {f"{row['exchange']}:{row['cik']}:{row['symbol']}" for row in sample["sample_targets"]}
    result_keys = {row["key"] for row in comparison["rows"]}
    if (comparison["scope"] != sample["sample_scope"] or keys != result_keys
            or comparison["input"]["day"] != sample["session"]):
        raise ValueError("Replay session or issuer scope mismatch")
    diagnostics = sample["minimum_evidence_comparison"]["after"]
    detail = diagnostics["us_independent_valuation"]["by_symbol"]
    fieldnames = ["ticker", "hold", "independent_hold", "risks", "inputs", "multiples", "follow_up"]
    writer = csv.DictWriter(sys.stdout, fieldnames)
    writer.writeheader()
    hits = Counter()
    for row in comparison["rows"]:
        if row["after"] != "pending":
            continue
        ticker = row["key"].rsplit(":", 1)[-1]
        issuer = detail.get(ticker, {})
        multiples = {k: v["multiple"] for k, v in issuer.get("metrics", {}).items()}
        risk = issuer.get("risk", {})
        inputs = issuer.get("route_inputs", {})
        methods = []
        # These screens identify investigation targets only. A multiple alone
        # says nothing about capital structure, recurrence or stale inputs.
        if 0 < multiples.get("book_value", 0) <= .70:
            methods.append("asset_discount")
        if 0 < multiples.get("free_cash_flow", 0) <= 10 and 0 < multiples.get("operating_cash_flow", 0) <= 12.5:
            methods.append("operating_cash_discount")
        if risk.get("recent_loss") and 0 < multiples.get("normalized_eps", 0) <= 12:
            methods.append("historical_earnings")
        if inputs.get("verified_history") and not risk.get("shrinking_cash") and inputs.get("discount_signal"):
            methods.append("price_recovery_with_discount")
        if (0 < multiples.get("price_sales", 0) <= 1
                and 0 < multiples.get("operating_cash_flow", 0) <= 10
                and not risk.get("financial_hold")):
            methods.append("absolute_operating_value")
        hits.update(methods)
        writer.writerow(dict(ticker=ticker, hold=row["after_hold"],
                             independent_hold=issuer.get("hold_reason", "not_recorded"),
                             risks=";".join(k for k, v in risk.items() if v),
                             inputs=";".join(f"{k}={v}" for k, v in inputs.items()),
                             multiples=";".join(f"{k}={v}" for k, v in multiples.items()),
                             follow_up=";".join(methods)))
    print(json.dumps(hits, sort_keys=True), file=sys.stderr)


if __name__ == "__main__":
    main()
