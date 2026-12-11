"""Collect a small fixed US sample for the same-input operating comparison."""
from datetime import date, timedelta
import json
import os
import re
from pathlib import Path
import sys
import time
from urllib.request import Request, build_opener

from us_alpaca_close_probe import collect, request_bars, split_audit
from us_alpaca_history import pages
from us_finzdata_probe import NoRedirect
from us_sec_original_cover import verify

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
    for cik, name, symbol, exchange in directory["data"]:
        if exchange in ("Nasdaq", "NYSE"):
            issuers.setdefault(cik, set()).add(symbol)
            tickers.setdefault(symbol, set()).add((cik, exchange, name))
    targets = []
    for symbol in sorted(SYMBOLS):
        listings = tickers.get(symbol, set())
        if len(listings) != 1:
            continue
        cik, exchange, name = next(iter(listings))
        if issuers[cik] == {symbol}:
            targets.append({"symbol": symbol, "exchange": exchange, "cik": cik, "name": name})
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
    sec_fetch_ms = round((time.monotonic() - started) * 1000)
    ratios = {}
    cutoff = day - timedelta(days=365)
    try:
        bars = pages(cutoff, day, scope,
                     lambda start, end, symbols, token:
                     request_bars(start, end, symbols, "split", 7500, key, secret, token))
        for symbol in scope:
            sessions = sorted(session for code, session in bars if code == symbol)
            if len(sessions) >= 235 and sessions[0] <= cutoff + timedelta(days=7) and sessions[-1] == day:
                close = bars[symbol, day]
                ratios[symbol] = [str(close), format(close / bars[symbol, sessions[0]], ".8g")]
    except (OSError, ValueError):
        pass  # The no-history comparison remains meaningful.
    root.write_text(json.dumps({"day": str(day), "targets": targets, "quotes": quotes, "splits": splits,
                                "fx": rates[0]["rate"], "facts": facts, "failures": failures,
                                "sec_fetch_ms": sec_fetch_ms,
                                "history": {"date": str(day), "benchmark": "IWV", "one_year_price_ratio": ratios},
                                "sec_and_fx_bytes": bytes_read}))


def original_covers(path, holds):
    from xml.etree.ElementTree import ParseError

    sample = json.loads(path.read_text())
    work = json.loads(holds.read_text())
    agent = os.environ["SEC_USER_AGENT"].strip()
    received = 0

    def fetch(url):
        nonlocal received
        time.sleep(.20)
        with build_opener(NoRedirect()).open(Request(url, headers={"User-Agent": agent}), timeout=12) as response:
            body = response.read(32_000_001)
        received += len(body)
        if not 0 < len(body) <= 32_000_000:
            raise ValueError("Original document exceeds the limit")
        return body

    results = {}
    for item in work[:12]:
        symbol = item["symbol"]
        cik, accession = item["cik"], item["accession"]
        if (item["form"] not in ("10-K", "10-Q", "20-F", "40-F")
                or not re.fullmatch(r"[0-9]{10}-[0-9]{2}-[0-9]{6}", accession)):
            results[symbol] = {"status": "unsupported_filing"}
            continue
        try:
            result = verify(cik, (date.fromisoformat(item["filed"]), str(cik), accession), fetch, symbol, False)
            results[symbol] = {**result, "accession": accession}
        except (OSError, ValueError, ParseError) as error:
            results[symbol] = {"status": "held", "reason": str(error)[:240]}
    sample["original_cover"] = results
    sample["original_cover_bytes"] = received
    path.write_text(json.dumps(sample))


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[2] == "--original-covers":
        original_covers(Path(sys.argv[1]), Path(sys.argv[3]))
    else:
        main(Path(sys.argv[1]), date.fromisoformat(sys.argv[2]))
