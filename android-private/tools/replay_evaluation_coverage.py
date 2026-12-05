"""Audit formal coverage and a conservative monitoring interval from a saved CI ZIP."""
import argparse
import json
from zipfile import ZipFile


def measurement(total, closes, established, simple):
    if not (0 <= established <= closes <= total and 0 <= simple <= closes and total > 0):
        raise ValueError("Coverage counters do not share a verified scope")
    minimum = max(established, simple)
    maximum = min(closes, established + simple)
    return {
        "monitored_at_least": minimum,
        "monitored_at_most": maximum,
        "monitoring_percent_at_least": round(100 * minimum / total, 4),
        "monitoring_percent_at_most": round(100 * maximum / total, 4),
    }


def audit(archive):
    def load(name):
        return json.loads(archive.read(name))

    jp, jp_prices = load("jpx-valuation.json"), load("jpx-price-first.json")
    us = load("us-archived-coverage.json")
    valuation = us["valuation"]
    if (not jp["universe_verified"] or jp["trading_date"] != jp_prices["trade_date"]
            or jp["scope"] != jp_prices["scope"] or jp_prices["status"] != "exploration_only"
            or not jp_prices["rights"] or jp_prices["source"] != "JPX official daily PDF"
            or us["status"] != "completed_scope" or valuation["listing_date"] != us["trade_date"]
            or valuation["scope"] != us["scope"]):
        raise ValueError("Saved evidence does not establish comparable scopes")
    return {
        "JPX": {
            "trade_date": jp["trading_date"], "scope": jp["scope"],
            "strict_financial": jp["strict_assessed"], "formal_flexible": jp["flexible_added"],
            "formal_total": jp["total_assessed"], "verified_simple": jp_prices["assessable"],
            **measurement(jp["scope"], jp["closes"], jp["total_assessed"], jp_prices["assessable"]),
        },
        "US": {
            "trade_date": us["trade_date"], "scope": us["scope"],
            "strict_financial": valuation["strict_assessed"], "formal_flexible": valuation["partial_assessed"],
            "formal_total": valuation["total_assessed"], "verified_simple": valuation["us_price_shock_assessable"],
            "reference_only_by_route": valuation["estimated_routes"],
            **measurement(us["scope"], us["closes"], valuation["primary_assessed"],
                          valuation["us_price_shock_assessable"]),
        },
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact", help="Saved build30-coverage ZIP")
    with ZipFile(parser.parse_args().artifact) as saved:
        print(json.dumps(audit(saved), ensure_ascii=False, indent=2))
