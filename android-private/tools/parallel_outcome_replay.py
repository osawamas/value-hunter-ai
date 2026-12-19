"""Evaluate archived model signals against later closes on one comparable price basis."""
import argparse
import csv
from datetime import date
from decimal import Decimal
import json
from pathlib import Path
from zipfile import ZipFile


def read_quotes(path):
    quotes = {}
    with path.open(newline="", encoding="utf-8") as stream:
        for row in csv.DictReader(stream):
            session = date.fromisoformat(row["date"])
            close = Decimal(row["close"])
            by_date = quotes.setdefault(row["symbol"], {})
            if session in by_date or not close.is_finite() or close <= 0:
                raise ValueError("Each close must be positive and unique per symbol and date")
            by_date[session] = close
    return quotes


def compare(cohort, quotes, start, benchmark, horizon):
    benchmark_quotes = quotes.get(benchmark, {})
    days = sorted(day for day in benchmark_quotes if day >= start)
    if not days or days[0] != start or len(days) <= horizon:
        return {"status": "benchmark_window_not_available"}
    window = days[:horizon + 1]
    reference = benchmark_quotes[window[-1]] / benchmark_quotes[start] - 1
    output = {}
    models = sorted({name for scores in cohort.values() for name in scores})
    for model in models:
        candidates = [symbol for symbol, scores in cohort.items() if model in scores and scores[model][0] > 0]
        returns, drawdowns = [], []
        for symbol in candidates:
            observations = quotes.get(symbol, {})
            if any(day not in observations for day in window):
                continue
            prices = [observations[day] for day in window]
            peak, drawdown = prices[0], Decimal(0)
            for price in prices:
                peak = max(peak, price)
                drawdown = min(drawdown, price / peak - 1)
            returns.append(prices[-1] / prices[0] - 1)
            drawdowns.append(drawdown)
        count = len(returns)
        output[model] = {"signals": len(candidates), "observed": count, "missing": len(candidates) - count,
                         "positive": sum(value > 0 for value in returns),
                         "beat_benchmark": sum(value > reference for value in returns),
                         "positive_rate": str(Decimal(sum(value > 0 for value in returns)) / count) if count else None,
                         "benchmark_outperformance_rate": str(Decimal(sum(value > reference for value in returns)) / count) if count else None,
                         "mean_excess_return": str(sum(returns) / count - reference) if count else None,
                         "mean_max_drawdown": str(sum(drawdowns) / count) if count else None,
                         "worst_drawdown": str(min(drawdowns)) if count else None}
    return {"status": "compared", "benchmark": benchmark, "benchmark_return": str(reference),
            "signal_session": start.isoformat(), "end_session": window[-1].isoformat(),
            "hold_sessions": horizon, "models": output}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="build30 coverage artifact with frozen model results")
    parser.add_argument("quotes", type=Path, help="same-basis close CSV with date,symbol,close including benchmark")
    parser.add_argument("--market", choices=("us", "jp"), required=True)
    parser.add_argument("--benchmark", required=True)
    parser.add_argument("--sessions", type=int, default=21)
    args = parser.parse_args()
    if args.sessions < 1:
        parser.error("--sessions must be positive")
    with ZipFile(args.archive) as bundle:
        if args.market == "us":
            report = json.loads(bundle.read("us-archived-coverage.json"))
            models = report["valuation"]["us_parallel_models"]
            session = report["trade_date"]
        else:
            report = json.loads(bundle.read("jpx-valuation.json"))
            models = report["market_activity"]["parallel_models"]
            session = report["trading_date"]
    print(json.dumps(compare(models["by_symbol"], read_quotes(args.quotes), date.fromisoformat(session),
                             args.benchmark, args.sessions), indent=2))


if __name__ == "__main__":
    main()
