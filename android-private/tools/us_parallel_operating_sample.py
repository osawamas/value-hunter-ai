"""Collect a small fixed US sample for the same-input operating comparison."""
from datetime import date
import json
import os
from pathlib import Path
import sys
import time
from urllib.request import Request, build_opener

from us_alpaca_close_probe import collect, split_audit
from us_finzdata_probe import NoRedirect

SYMBOLS = set("AAL AAPL ABNB BBY BWA CCL CROX CVS DELL ETSY F FSLR GM HBI HPQ IBM JBL KSS MAT MU NKE PARA PYPL TGT UAL WBA WDC ZM".split())


def main(root, day):
    agent = os.environ["SEC_USER_AGENT"].strip()
    key = os.environ["ALPACA_PAPER_KEY_ID"]
    secret = os.environ["ALPACA_PAPER_SECRET_KEY"]
    if not agent or not key or not secret:
        raise ValueError("Missing configured provider credentials")
    bytes_read = 0

    def read(url):
        nonlocal bytes_read
        with build_opener(NoRedirect()).open(Request(url, headers={"User-Agent": agent}), timeout=12) as res:
            content = res.read(16_000_001)
        bytes_read += len(content)
        if len(content) > 16_000_000:
            raise ValueError("Response exceeds limit")
        return json.loads(content)

    directory = read("https://www.sec.gov/files/company_tickers_exchange.json")
    issuers = {}
    tickers = {}
    for cik, _, symbol, exchange in directory["data"]:
        if exchange in ("Nasdaq", "NYSE"):
            issuers.setdefault(cik, set()).add(symbol)
            tickers.setdefault(symbol, set()).add((cik, exchange))
    targets = []
    for symbol in sorted(SYMBOLS):
        listings = tickers.get(symbol, set())
        if len(listings) != 1:
            continue
        cik, exchange = next(iter(listings))
        if issuers[cik] == {symbol}:
            targets.append({"symbol": symbol, "exchange": exchange, "cik": cik})
    scope = [row["symbol"] for row in targets]
    if not scope:
        raise ValueError("No unambiguous listed symbols")
    quote_status, quotes = collect(day, scope, key, secret)
    split_status, splits = split_audit(day, [*scope, "NFLX"], key, secret)
    if splits is None or splits.get("NFLX") != "2025-11-17" or not quotes:
        raise ValueError(f"Unverified prices or splits: {quote_status['status']}/{split_status['status']}")
    splits = {symbol: effective for symbol, effective in splits.items() if symbol in scope}
    rates = read(f"https://api.frankfurter.dev/v2/rates?date={day}&base=USD&quotes=JPY")
    if len(rates) != 1 or (rates[0]["date"], rates[0]["base"], rates[0]["quote"]) != (str(day), "USD", "JPY"):
        raise ValueError("Unexpected USD/JPY session")
    facts = {}
    failures = []
    started = time.monotonic()
    for row in targets:
        symbol = row["symbol"]
        try:
            time.sleep(.18)
            facts[symbol] = read(f"https://data.sec.gov/api/xbrl/companyfacts/CIK{row['cik']:010d}.json")
        except (OSError, ValueError) as error:
            failures.append({"symbol": symbol, "error": type(error).__name__})
    if not facts:
        raise ValueError("No SEC financial responses")
    root.write_text(json.dumps({"day": str(day), "targets": targets, "quotes": quotes, "splits": splits,
                                "fx": rates[0]["rate"], "facts": facts, "failures": failures,
                                "sec_fetch_ms": round((time.monotonic() - started) * 1000),
                                "sec_and_fx_bytes": bytes_read}))


if __name__ == "__main__":
    main(Path(sys.argv[1]), date.fromisoformat(sys.argv[2]))
