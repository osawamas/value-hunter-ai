"""Run diagnostic-only counterfactuals on an existing Build30 ZIP."""
import argparse
import json
from collections import Counter
from itertools import combinations
from zipfile import ZipFile


CUTOFFS = {
    "book_value": (.3, .5, .7, 1),
    "reported_eps": (5, 8, 10, 12),
    "normalized_eps": (5, 8, 10, 12),
    "operating_cash_flow": tuple(100 / y for y in (8, 10, 12, 15)),
    "free_cash_flow": tuple(100 / y for y in (5, 8, 10, 15)),
    "price_sales": (.3, .6, 1, 1.5),
    "net_cash_floor": (.5, 1),
}
HIGH = {"book_value": 2.5, "reported_eps": 25, "normalized_eps": 25,
        "operating_cash_flow": 25, "free_cash_flow": 25, "price_sales": 3}


def gates(row, metric):
    risk = row["risk"]
    thresholds = 5 if metric.get("scope") == "sic4" else 20
    return frozenset(name for name, blocked in {
        "financial_risk": risk["financial_hold"] or risk["shrinking_cash"] or risk["disclosure"],
        "recent_loss": risk["recent_loss"],
        "peer_support": (metric.get("peer_count", 0) < thresholds
                         or metric.get("percentile") is None or metric["percentile"] > .3),
        "opposing_multiple": any(m["direction"] == "high" for m in row["metrics"].values()),
    }.items() if blocked)


def compare(valuation):
    inputs = valuation["unassessed_evidence_by_symbol"]
    details = valuation["us_independent_valuation"]["by_symbol"]
    reasons = valuation["condition_barriers_by_symbol"]
    groups = {name: {symbol for symbol, row in inputs.items() if name in row["available_inputs"]}
              for name in ("book_share_basis", "cash_flow_share_basis")}
    complete = {}
    directions = {}
    for route, limits in CUTOFFS.items():
        directions[route] = {}
        for limit in limits:
            count = Counter()
            for symbol in inputs:
                metric = details.get(symbol, {}).get("metrics", {}).get(route, {})
                multiple = metric.get("multiple")
                result = ("unavailable" if multiple is None else "discount" if multiple <= limit
                          else "premium" if route in HIGH and multiple >= HIGH[route] else "middle")
                count[result] += 1
            directions[route][str(round(limit, 4))] = dict(count)
    for group, symbols in groups.items():
        route = "book_value" if group.startswith("book") else "operating_cash_flow"
        cutoff = .5 if route == "book_value" else 100 / 12
        discounted = {symbol: gates(details[symbol], metric) for symbol in symbols if symbol in details
                      and (metric := details[symbol]["metrics"].get(route)) is not None
                      and 0 < metric["multiple"] <= cutoff}
        gates_to_try = ("financial_risk", "recent_loss", "peer_support", "opposing_multiple")
        trials = {"+".join(removed) or "all_gates": sum(blocks <= set(removed) for blocks in discounted.values())
                  for size in (0, 1, 2, 4) for removed in combinations(gates_to_try, size)}
        complete[group] = {"total": len(symbols), "with_recorded_multiple": sum(
            route in details.get(symbol, {}).get("metrics", {}) for symbol in symbols),
            "main_holds": dict(Counter(reasons[symbol][0] for symbol in symbols)),
            "ratio_screen_discount": len(discounted), "diagnostic_gate_trials": trials}
    peers = {}
    for route in CUTOFFS:
        ranks = [details.get(symbol, {}).get("metrics", {}).get(route, {}).get("percentile") for symbol in inputs]
        peers[route] = {str(limit): sum(rank is not None and rank <= limit for rank in ranks)
                        for limit in (.1, .2, .3)}
    standalone = Counter()
    for symbol in inputs:
        row = details.get(symbol)
        if row is None or row.get("status") != "provisional":
            continue
        risk = row["risk"]
        metrics = row["metrics"]
        if any(risk[k] for k in ("financial_hold", "shrinking_cash", "disclosure")):
            continue
        if any(m["direction"] == "high" for m in metrics.values()):
            continue

        def deep(name, limit):
            metric = metrics.get(name, {})
            return metric.get("direction") == "cheap" and 0 < metric.get("multiple", 0) <= limit

        loss = risk["recent_loss"]
        if deep("net_cash_floor", .75):
            standalone["net_cash_floor"] += 1
        elif deep("free_cash_flow", 5 if loss else 6.66) and (not loss or deep("operating_cash_flow", 8.33)):
            standalone["free_cash_flow"] += 1
        elif not loss and deep("book_value", .30):
            standalone["book_value"] += 1
    return {"groups": complete, "overlap": len(set.intersection(*groups.values())),
            "directions": directions, "peer_percentile_screen": peers, "reference_notification_financial_ceiling": dict(standalone), "limitations": [
                "Recorded multiples only; missing metrics do not imply a negative valuation.",
                "Trials are diagnostic and do not change formal results.",
                "The artifact does not reconstruct issuer class, filing quality, alternate period or production confidence gates.",
                "Reference notification counts omit budget, other confirmed market evidence, and prior notifications."]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact")
    args = parser.parse_args()
    with ZipFile(args.artifact) as bundle:
        result = json.loads(bundle.read("us-archived-coverage.json"))
    print(json.dumps(compare(result["valuation"]), indent=2, sort_keys=True))
