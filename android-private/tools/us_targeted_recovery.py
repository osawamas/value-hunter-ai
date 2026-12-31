"""Refresh only symbols selected from the saved US coverage audit."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import date
from decimal import Decimal
import json
import os
from pathlib import Path
from threading import Lock
import time
from urllib.error import HTTPError
from urllib.request import Request, build_opener

from compare_us_recovery_snapshot import compare
from us_alpaca_close_probe import collect, split_audit
from us_finzdata_probe import NoRedirect


def reference_symbols(valuation):
    for symbol, row in valuation["us_independent_valuation"]["by_symbol"].items():
        if row["status"] != "provisional":
            continue
        risk = row["risk"]
        metrics = row["metrics"]
        if any(risk[k] for k in ("financial_hold", "shrinking_cash", "disclosure")) or any(
                m["direction"] == "high" for m in metrics.values()):
            continue

        def deep(name, limit):
            m = metrics.get(name, {})
            return m.get("direction") == "cheap" and 0 < m.get("multiple", 0) <= limit

        loss = risk["recent_loss"]
        if (deep("net_cash_floor", .75)
                or deep("free_cash_flow", 5 if loss else 6.66) and (not loss or deep("operating_cash_flow", 8.33))
                or not loss and deep("book_value", .30)):
            yield symbol


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    root = args.directory
    report = json.loads((root / "us-archived-coverage.json").read_text())
    scope = json.loads((root / "verified-scope.json").read_text())
    day = date.fromisoformat(scope["trade_date"])
    if day.isoformat() != report["trade_date"] or report["status"] != "completed_scope":
        raise ValueError("Historical listing and market audit do not match")
    valuation = report["valuation"]
    recovery = compare(valuation)["symbols"]
    reference = sorted(reference_symbols(valuation))
    symbols = sorted(set(recovery) | set(reference))
    if not symbols or len(symbols) > 200 or not set(symbols) <= set(scope["symbols"]):
        raise ValueError("Expected a bounded subset of the verified market")
    key = os.environ["ALPACA_PAPER_KEY_ID"]
    secret = os.environ["ALPACA_PAPER_SECRET_KEY"]
    if not key or not secret or not os.getenv("SEC_USER_AGENT", "").strip():
        raise ValueError("Required provider credentials are unavailable")
    quote_status, quotes = collect(day, symbols, key, secret)
    split_status, splits = split_audit(day, symbols, key, secret)
    if splits is None:
        raise ValueError(f"Corporate actions unverified: {split_status['status']}")
    (root / "targeted_quotes.json").write_text(json.dumps(quotes))
    (root / "targeted_splits.json").write_text(json.dumps(splits))

    def download(url, agent="Value Hunter AI public data validation"):
        with build_opener(NoRedirect()).open(Request(url, headers={"User-Agent": agent}), timeout=10) as response:
            content = response.read(32_000_001)
        if len(content) > 32_000_000:
            raise ValueError("Provider response exceeds bounded size")
        return json.loads(content)

    fx = download(f"https://api.frankfurter.dev/v2/rates?date={day}&base=USD&quotes=JPY")
    if len(fx) != 1 or fx[0]["date"] != str(day) or (fx[0]["base"], fx[0]["quote"]) != ("USD", "JPY"):
        raise ValueError("Unexpected USD/JPY rate")
    rate = Decimal(str(fx[0]["rate"]))
    if not rate.is_finite() or not 50 <= rate <= 300:
        raise ValueError("Unexpected USD/JPY value")
    (root / "targeted_scope.json").write_text(json.dumps({
        "trade_date": str(day), "recovery": recovery, "reference": reference,
        "quote_status": quote_status, "split_status": split_status, "fx": str(rate)}))
    agent = os.environ["SEC_USER_AGENT"].strip()
    directory = download("https://www.sec.gov/files/company_tickers_exchange.json", agent)
    (root / "targeted_directory.json").write_text(json.dumps(directory))
    rows = directory["data"]
    ids = {}
    for cik, _, ticker, _ in rows:
        if ticker in recovery:
            ids.setdefault(ticker, set()).add(cik)
    output = root / "targeted_sec"
    output.mkdir(exist_ok=True)
    clock = Lock()
    next_request = 0.0

    def fetch(task):
        nonlocal next_request
        suffix, cik = task
        name = f"CIK{cik:010d}.json"
        local = output / f"{suffix}-{name}"
        if local.is_file():
            return "cached"
        url = ("https://data.sec.gov/api/xbrl/companyfacts/" if suffix == "facts"
               else "https://data.sec.gov/submissions/") + name
        with clock:
            time.sleep(max(0, next_request - time.monotonic()))
            next_request = time.monotonic() + .28
        try:
            data = download(url, agent)
            # Submissions metadata is used only for identity and SIC.
            if suffix == "issuer":
                data = {k: data.get(k) for k in ("cik", "sic")}
            local.write_text(json.dumps(data))
            return "downloaded"
        except HTTPError as error:
            return f"http_{error.code}"
        except (OSError, ValueError) as error:
            return type(error).__name__

    ciks = sorted(set().union(*(x for x in ids.values() if len(x) == 1)))
    with ThreadPoolExecutor(max_workers=3) as pool:
        from collections import Counter
        outcomes = Counter(pool.map(fetch, [(role, cik) for role in ("facts", "issuer") for cik in ciks]))
    (root / "targeted_acquisition.json").write_text(json.dumps(outcomes))
    print(json.dumps({"scope": len(symbols), "filing_issuers": len(ciks), "sec": dict(outcomes)}))


if __name__ == "__main__":
    main()
