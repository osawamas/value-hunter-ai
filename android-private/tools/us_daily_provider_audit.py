"""Verify access and response shape on CI. Persist counts only, never price rows or credentials."""

from datetime import date, datetime, time
from http.client import HTTPException, HTTPSConnection
import json
import os
from pathlib import Path
from time import monotonic, sleep
from urllib.parse import urlencode
from zoneinfo import ZoneInfo

from us_massive_probe import coverage as massive_coverage, ProbeError

NY = ZoneInfo("America/New_York")
SYMBOLS = {"AAPL", "BRK.B", "CMCT", "IWV", "NVDA"}
DATES = [date(2026, 12, day) for day in (22, 23, 24, 28)]
DOLT = "/api/v1alpha1/post-no-preference/stocks"


def request(host, path, headers=None):
    started = monotonic()
    connection = HTTPSConnection(host, timeout=12)
    try:
        connection.request("GET", path, headers=headers or {})
        response = connection.getresponse()
        status = response.status
        if status != 200:
            return {"status": f"http_{status}", "elapsed_ms": round((monotonic() - started) * 1000)}, None
        raw = response.read(16_777_217)
        meta = {"status": "http_200", "elapsed_ms": round((monotonic() - started) * 1000), "bytes": len(raw)}
        if len(raw) > 16_777_216:
            return {**meta, "status": "body_limit"}, None
        data = json.loads(raw)
        return (meta, data) if isinstance(data, dict) else ({**meta, "status": "unexpected_json"}, None)
    except TimeoutError:
        return {"status": "timeout"}, None
    except (OSError, HTTPException, ValueError) as error:
        return {"status": type(error).__name__}, None
    finally:
        connection.close()


def dolt(day):
    symbols = ",".join(f"'{symbol}'" for symbol in sorted(SYMBOLS))
    query = (f"SELECT act_symbol AS symbol,date AS trading_date,close FROM ohlcv WHERE date='{day}' "
             f"AND close>0 AND act_symbol IN ({symbols})")
    meta, data = request("www.dolthub.com", DOLT + "?" + urlencode({"q": query}))
    if data is None:
        return meta, {}
    if data.get("query_execution_status") != "Success" or not isinstance(data.get("rows"), list):
        return {**meta, "status": "query_not_success"}, {}
    output = {}
    try:
        for row in data["rows"]:
            symbol = row["symbol"]
            if symbol not in SYMBOLS or symbol in output or row["trading_date"] != str(day):
                raise ValueError
            price = float(row["close"])
            if not 0 < price < float("inf"):
                raise ValueError
            output[symbol] = price
    except (ValueError, TypeError, KeyError, OverflowError):
        return {**meta, "status": "invalid_rows"}, {}
    return {**meta, "status": "parsed", "received": len(output)}, output


def sip(day, key, secret, reference):
    if not key or not secret:
        return {"status": "credentials_unavailable"}
    start = datetime.combine(day, time(0), NY)
    end = datetime.combine(day, time(23, 59, 59), NY)
    params = {"feed": "sip", "timeframe": "1Day", "adjustment": "raw", "limit": 100,
              "symbols": ",".join(sorted(SYMBOLS)), "start": start.isoformat(), "end": end.isoformat()}
    meta, data = request("data.alpaca.markets", "/v2/stocks/bars?" + urlencode(params),
                         {"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret})
    if data is None:
        return meta
    if data.get("next_page_token"):
        return {**meta, "status": "paginated_sample_unverified"}
    output = {}
    try:
        for symbol, bars in data["bars"].items():
            if symbol not in SYMBOLS or len(bars) != 1:
                raise ValueError
            bar = bars[0]
            stamp = datetime.fromisoformat(bar["t"].replace("Z", "+00:00"))
            if stamp.tzinfo is None or stamp.astimezone(NY).date() != day or not 0 < bar["c"] < float("inf"):
                raise ValueError
            output[symbol] = bar["c"]
    except (AttributeError, ValueError, TypeError, KeyError, OverflowError):
        return {**meta, "status": "invalid_rows"}
    shared = output.keys() & reference.keys()
    return {**meta, "status": "parsed", "received": len(output), "missing": len(SYMBOLS - output.keys()),
            "dolthub_overlap": len(shared), "dolthub_different": sum(output[s] != reference[s] for s in shared)}


def massive(day, key):
    if not key:
        return {"status": "credentials_unavailable"}
    meta, data = request("api.massive.com", f"/v2/aggs/grouped/locale/us/market/stocks/{day}?adjusted=false&include_otc=false",
                         {"Authorization": f"Bearer {key}"})
    if data is None:
        return meta
    try:
        return {**meta, **massive_coverage(day, data, SYMBOLS), "status": "parsed"}
    except (ProbeError, ValueError, TypeError, OverflowError):
        return {**meta, "status": "invalid_or_empty"}


def main():
    key = os.getenv("ALPACA_PAPER_KEY_ID")
    secret = os.getenv("ALPACA_PAPER_SECRET_KEY")
    massive_key = os.getenv("MASSIVE_API_KEY")
    now = datetime.now(NY)
    rows = []
    for day in DATES:
        close_hour = 13 if day.day == 24 else 16
        if now < datetime.combine(day, time(close_hour), NY):
            rows.append({"day": str(day), "status": "session_not_closed"})
            continue
        dolt_meta, reference = dolt(day)
        sip_meta = sip(day, key, secret, reference) if now >= datetime.combine(day, time(close_hour, 15), NY) \
            else {"status": "delay_window_not_open"}
        massive_meta = massive(day, massive_key) if now >= datetime.combine(day, time(20, 15), NY) \
            else {"status": "basic_publication_window_not_open"}
        rows.append({"day": str(day), "dolthub": dolt_meta, "alpaca_daily_sip": sip_meta, "massive": massive_meta})
        if sip_meta["status"] in {"http_401", "http_403", "http_429"}:
            key = None
        if massive_meta["status"] in {"http_401", "http_403", "http_429"}:
            massive_key = None
        if massive_key:
            sleep(13)
    result = {"scope": "five_requested_symbols_not_market_coverage", "holiday_skipped": "2026-12-25", "days": rows}
    Path("us-daily-provider-audit-ci.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result))


if __name__ == "__main__":
    main()
