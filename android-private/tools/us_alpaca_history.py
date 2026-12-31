"""Collect split-adjusted Alpaca SIP history into a private resumable local database."""
import argparse
from collections import Counter
from datetime import date, timedelta
from decimal import Decimal
import json
import os
from pathlib import Path
import re
import sqlite3
from statistics import median
import time
from urllib.error import HTTPError

from price_first_rule_search import RuleSearch, BroadRuleSearch, broad_features
from market_activity_history import dimensions, encode, recovery, resilient, worst_drawdown
from us_alpaca_close_probe import read_bars, request_bars, valuation_history


def price_shock(series, benchmark_sessions, day, benchmark_prices=None):
    """Price-first exploration only; no financial prerequisites or valuation claims."""
    if len(series) < 6 or series[-1][0] != day:
        return None
    recent = series[-21:]
    sessions = [session for session, _ in recent]
    expected = sorted(session for session in benchmark_sessions if sessions[0] <= session <= day)
    if sessions != expected or any(not price.is_finite() or price <= 0 for _, price in recent):
        return None
    close = recent[-1][1]
    one = close / recent[-2][1] - 1
    five = close / recent[-6][1] - 1
    # Fixed starting thresholds; calibrate on separate historical periods.
    shock = one <= Decimal("-0.08") or five <= Decimal("-0.15")
    result = {"close": str(close), "one_day": str(one), "five_day": str(five),
              "sessions": len(recent), "shock": shock}
    # Exclude the event day from the baseline. A floor prevents stale/flat
    # prices from manufacturing an infinite anomaly ratio.
    if len(recent) == 21:
        baseline = median(abs(recent[i][1] / recent[i-1][1] - 1) for i in range(1, 20))
        relative = one <= -max(Decimal("0.04"), baseline * 5)
        result.update({"baseline_abs_median": str(baseline), "relative_shock": relative,
                       "shock": shock or relative})
    # Compare like-for-like sessions; an absent benchmark is unknown, not flat.
    if benchmark_prices is not None:
        market = [benchmark_prices.get(session) for session in (day, sessions[-2], sessions[-6])]
        if all(value is not None and value.is_finite() and value > 0 for value in market):
            market_one = market[0] / market[1] - 1
            market_five = market[0] / market[2] - 1
            result.update({"benchmark_one_day": str(market_one), "benchmark_five_day": str(market_five)})
    return result


def five_year_start(day):
    try:
        return day.replace(year=day.year - 5)
    except ValueError:
        return day.replace(year=day.year - 5, day=28)


class DownloadBudget(Exception):
    pass


def pages(start, day, symbols, fetch, volumes=None):
    rows, tokens = {}, set()
    token = None
    for _ in range(20):
        page = fetch(start, day, symbols, token)
        values = read_bars(page, symbols, start, day)
        if rows.keys() & values.keys():
            raise ValueError("Duplicate historical bar across pages")
        rows.update(values)
        if volumes is not None:
            for key, raw in zip(values, (row for bars in page["bars"].values() for row in bars)):
                volume = raw.get("v")
                if type(volume) is int and 0 < volume <= 10 ** 12:
                    volumes[key] = volume
        token = page["next_page_token"]
        if token is None:
            return rows
        if not isinstance(token, str) or not token or len(token) > 2048 or token in tokens:
            raise ValueError("Invalid Alpaca pagination token")
        tokens.add(token)
    raise ValueError("Five-year pagination limit exceeded")


def schema(db):
    db.executescript("""
        CREATE TABLE IF NOT EXISTS series (
            symbol TEXT PRIMARY KEY,
            start TEXT NOT NULL,
            checked_through TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS close (
            symbol TEXT NOT NULL,
            session TEXT NOT NULL,
            value TEXT NOT NULL,
            PRIMARY KEY (symbol, session)
        );
        CREATE TABLE IF NOT EXISTS volume (
            symbol TEXT NOT NULL, session TEXT NOT NULL, value INTEGER NOT NULL,
            PRIMARY KEY (symbol, session)
        );
    """)


def update_batch(db, batch, start, day, previous, fetch):
    begin = start if previous is None else max(start, previous - timedelta(days=14))
    volumes = {}
    rows = pages(begin, day, batch, fetch, volumes)
    if previous is not None:
        old = {(code, date.fromisoformat(session)): Decimal(value)
               for code in batch for session, value in db.execute(
                   "SELECT session, value FROM close WHERE symbol=? AND session BETWEEN ? AND ?",
                   (code, begin.isoformat(), previous.isoformat()))}
        overlap = {key: value for key, value in rows.items() if key[1] <= previous}
        if not old or old != overlap:
            # A split, symbol mapping change or provider correction may rebase history.
            volumes.clear()
            rows = pages(start, day, batch, fetch, volumes)
            begin = start
    with db:
        db.executemany("DELETE FROM close WHERE symbol=? AND (session>=? OR session<?)",
                       [(code, begin.isoformat(), start.isoformat()) for code in batch])
        db.executemany("INSERT INTO close VALUES (?,?,?)",
                       [(code, session.isoformat(), str(value)) for (code, session), value in rows.items()])
        db.executemany("DELETE FROM volume WHERE symbol=? AND (session>=? OR session<?)",
                       [(code, begin.isoformat(), start.isoformat()) for code in batch])
        db.executemany("INSERT INTO volume VALUES (?,?,?)",
                       [(code, session.isoformat(), value) for (code, session), value in volumes.items()])
        db.executemany("INSERT OR REPLACE INTO series VALUES (?,?,?)",
                       [(code, start.isoformat(), day.isoformat()) for code in batch])


def volume_ratio(points, volumes):
    if len(points) != 21:
        return None
    values = [volumes.get(session) for session, _ in points]
    if any(value is None for value in values):
        return None
    return Decimal(values[-1] * 20) / sum(values[:-1])


def collect(db, symbols, day, fetch):
    schema(db)
    start = five_year_start(day)
    pending = {}
    for code in dict.fromkeys(("IWV", *symbols)):
        checkpoint = db.execute("SELECT start, checked_through FROM series WHERE symbol=?", (code,)).fetchone()
        previous = None
        if checkpoint:
            old_start, last = map(date.fromisoformat, checkpoint)
            if last == day and old_start == start:
                continue
            if old_start <= start and timedelta(days=0) < day - last <= timedelta(days=31):
                previous = last
        pending.setdefault(previous, []).append(code)
    stop = None
    try:
        for previous, codes in pending.items():
            for offset in range(0, len(codes), 24):
                update_batch(db, codes[offset:offset + 24], start, day, previous, fetch)
    except HTTPError as error:
        stop = f"http_{error.code}"
        error.close()
    except (DownloadBudget, OSError, ValueError, KeyError, TypeError) as error:
        stop = type(error).__name__
    finished = {row[0] for row in db.execute("SELECT symbol FROM series WHERE start=? AND checked_through=?",
                                            (start.isoformat(), day.isoformat()))}
    benchmark = list(db.execute("SELECT session,value FROM close WHERE symbol='IWV' ORDER BY session"))
    market = {("IWV", date.fromisoformat(session)): Decimal(value) for session, value in benchmark}
    confirmed, legacy, horizons, one_year = {}, {}, {}, {}
    market_paths = {}
    price_shocks = {}
    benchmark_sessions = {session for _, session in market}
    benchmark_prices = {session: value for (_, session), value in market.items()}
    replay = Counter()
    discovery = RuleSearch(day)
    broad_discovery = BroadRuleSearch(day)
    market_dates = sorted(benchmark_sessions)
    market_index = {session: i for i, session in enumerate(market_dates)}
    eligible = Counter()
    full = final_close = returned = 0
    for code in finished.intersection(symbols):
        series, volumes = [], {}
        rows = db.execute("SELECT close.session, close.value, volume.value FROM close LEFT JOIN volume "
                          "ON volume.symbol=close.symbol AND volume.session=close.session "
                          "WHERE close.symbol=? ORDER BY close.session", (code,))
        for session, value, volume in rows:
            parsed_day = date.fromisoformat(session)
            series.append((parsed_day, Decimal(value)))
            if volume is not None:
                volumes[parsed_day] = volume
        shock = price_shock(series, benchmark_sessions, day, benchmark_prices)
        if shock is not None:
            price_shocks[code] = shock
        data = {(code, session): value for session, value in series}
        returned += bool(data)
        final_close += (code, day) in data
        five_year_span = (len(data) >= 1200 and min(key[1] for key in data) <= start + timedelta(days=7)
                          and (code, day) in data)
        full += five_year_span
        cutoff = day - timedelta(days=365)
        comparison = min((session for _, session in data if cutoff <= session <= cutoff + timedelta(days=7)),
                         default=None)
        window = sum(cutoff <= session <= day for _, session in data)
        if comparison and window >= 235 and (code, day) in data:
            base, close = data[code, comparison], data[code, day]
            if base > 0 and close > 0:
                one_year[code] = [str(close), format(close / base, ".8g")]
            path = [value for session, value in series if comparison <= session <= day]
            metrics = dimensions(path, 21)
            if metrics is not None:
                ratio = volume_ratio(series[-21:], volumes)
                ratio = format(ratio, ".6g") if ratio is not None else None
                market_paths[code] = [str(close), *encode(metrics), ratio, format(worst_drawdown(path), ".6g")]
        # Fixed global sampling grid, next-session entry and 21-session exit.
        # Require exact matching market sessions, including the feature window.
        if code != "IWV" and "IWV" in finished:
            for i in range(20, len(series)-22):
                session = series[i][0]
                mi = market_index.get(session, -1)
                if mi < 20 or mi % 22 != 0 or mi + 22 >= len(market_dates):
                    continue
                if [d for d, _ in series[i-20:i+23]] != market_dates[mi-20:mi+23]:
                    continue
                entry_day, entry = series[i+1]
                exit_day, exit_price = series[i+22]
                if min(entry, exit_price, benchmark_prices[entry_day], benchmark_prices[exit_day]) <= 0:
                    continue
                signal = price_shock(series[i-20:i+1], set(market_dates[mi-20:mi+1]), session, benchmark_prices)
                if signal is None or "benchmark_one_day" not in signal:
                    continue
                one = float(signal["one_day"])*100
                five = float(signal["five_day"])*100
                lag = one-float(signal["benchmark_one_day"])*100
                normal = float(signal["baseline_abs_median"])*100
                excess = float(exit_price/entry-benchmark_prices[exit_day]/benchmark_prices[entry_day])*100
                discovery.observe(session, entry_day, exit_day, one, five, lag, normal, excess, exit_price < entry)
                # Broad research is independent of shock; use only pre-entry data.
                if i >= 251 and mi >= 251:
                    past = series[i-251:i+1]
                    dates = market_dates[mi-251:mi+1]
                    if [d for d, _ in past] == dates:
                        features = broad_features([v for _, v in past], [benchmark_prices[d] for d in dates])
                        if features is not None:
                            broad_discovery.observe_pattern(session, entry_day, exit_day, features,
                                                            excess, exit_price < entry)
        # Non-overlapping observations using 252 past sessions and 21 later sessions.
        # Compare only exact benchmark dates. Uses today's listing scope.
        for index in range(251, len(series) - 21, 21):
            session, entry = series[index]
            future, exit_price = series[index + 21]
            market_entry, market_exit = market.get(("IWV", session)), market.get(("IWV", future))
            if market_entry is None or market_exit is None:
                continue
            if (session - series[index - 251][0]).days > 385:
                continue
            path = [value for _, value in series[index - 251:index + 1]]
            metrics = dimensions(path, 21)
            flag = recovery(metrics)
            group = "signal" if flag else "other"
            replay[group + "_windows"] += 1
            beat = exit_price * market_entry > entry * market_exit
            replay[group + "_beat_iwv"] += beat
            if resilient(metrics, worst_drawdown(path)):
                replay["resilient_windows"] += 1
                replay["resilient_beat_iwv"] += beat
            if flag:
                ratio = volume_ratio(series[index - 20:index + 1], volumes)
                if ratio is not None:
                    replay["signal_with_known_volume_windows"] += 1
                    replay["signal_with_known_volume_beat_iwv"] += beat
                    if ratio >= Decimal("0.85"):
                        replay["signal_passing_volume_gate_windows"] += 1
                        replay["signal_passing_volume_gate_beat_iwv"] += beat
        if "IWV" not in finished or code == "IWV":
            continue
        values = market | data
        if five_year_span:
            legacy.update(valuation_history(values, (code,), "IWV", day)["confirmed"])
        adaptive = valuation_history(values, (code,), "IWV", day, adaptive=True)
        eligible.update(adaptive["eligible_horizons"].values())
        confirmed.update(adaptive["confirmed"])
        horizons.update(adaptive["horizons"])
    return ({"trade_date": day.isoformat(), "scope": len(symbols),
             "request_complete": len(finished.intersection(symbols)), "symbols_with_bars": returned,
             "symbols_with_session_close": final_close, "five_year_span": full,
             "valuation_history_confirmed": len(confirmed), "legacy_history_confirmed": len(legacy),
             "eligible_by_years": eligible, "confirmed_by_years": Counter(horizons.values()), "stop": stop,
             "market_price_replay_21_sessions": replay, "market_paths": len(market_paths),
             "price_first_rule_search": discovery.report(),
             "broad_rule_search": broad_discovery.report(),
             "price_shock_assessable": len(price_shocks),
             "price_shock_candidates": sum(row["shock"] for row in price_shocks.values()),
             "price_relative_shock_candidates": sum(row.get("relative_shock", False) for row in price_shocks.values())},
            {"date": day.isoformat(), "benchmark": "IWV", "confirmed": confirmed,
             "horizons": horizons, "legacy_confirmed": legacy, "one_year_price_ratio": one_year,
             "market_paths": market_paths, "price_shocks": price_shocks})


def collect_short_shocks(symbols, day, fetch):
    """Acquire recent history across the universe before expensive five-year history."""
    start = day - timedelta(days=45)
    result, market = {}, {}
    completed = 0
    stop = None
    try:
        bars = pages(start, day, ["IWV"], fetch)
        market = {session: value for (_, session), value in bars.items()}
        if day not in market:
            return result, {"completed": 0, "stop": "benchmark_missing"}
        for offset in range(0, len(symbols), 100):
            batch = symbols[offset:offset+100]
            rows = pages(start, day, batch, fetch)
            grouped = {}
            for (code, session), value in rows.items():
                grouped.setdefault(code, []).append((session, value))
            for code, series in grouped.items():
                shock = price_shock(sorted(series), set(market), day, market)
                if shock is not None:
                    result[code] = shock
            completed += len(batch)
    except HTTPError as error:
        stop = f"http_{error.code}"
        error.close()
    except (DownloadBudget, OSError, ValueError, KeyError, TypeError) as error:
        stop = type(error).__name__
    return result, {"completed": completed, "stop": stop}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scope", type=Path, required=True)
    parser.add_argument("--database", type=Path, required=True)
    parser.add_argument("--history-output", type=Path)
    parser.add_argument("--time-budget", type=int, default=1800)
    args = parser.parse_args()
    raw = json.loads(args.scope.read_text(encoding="utf-8"))
    day = date.fromisoformat(raw["trade_date"])
    symbols = raw["symbols"]
    if not (0 < len(symbols) <= 12_000 and len(set(symbols)) == len(symbols)
            and all(re.fullmatch(r"[A-Z0-9.$+^=/_-]{1,24}", symbol) for symbol in symbols)):
        parser.error("Expected a verified listing scope")
    key, secret = (os.getenv(name, "").strip() for name in ("ALPACA_PAPER_KEY_ID", "ALPACA_PAPER_SECRET_KEY"))
    if not key or not secret:
        print(json.dumps({"scope": len(symbols), "status": "key_unconfigured"}))
        return
    deadline = time.monotonic() + args.time_budget
    calls = 0

    def fetch(start, end, batch, token):
        nonlocal calls
        if time.monotonic() + 13 >= deadline:
            raise DownloadBudget()
        calls += 1
        try:
            return request_bars(start, end, batch, "split", 7500, key, secret, token)
        finally:
            time.sleep(0.45)

    # Use at most one quarter of the existing budget for price-first collection.
    full_deadline = deadline
    deadline = min(full_deadline, time.monotonic() + min(240, args.time_budget / 4))
    short, short_report = collect_short_shocks(sorted(symbols), day, fetch)
    deadline = full_deadline
    args.database.parent.mkdir(parents=True, exist_ok=True)
    with sqlite3.connect(args.database) as db:
        report, history = collect(db, sorted(symbols), day, fetch)
    # Prefer a full-history observation on overlap; do not double count.
    history["price_shocks"] = short | history["price_shocks"]
    shocks = history["price_shocks"]
    report.update(price_shock_assessable=len(shocks),
                  price_shock_candidates=sum(row["shock"] for row in shocks.values()),
                  price_relative_shock_candidates=sum(row.get("relative_shock", False) for row in shocks.values()),
                  short_history=short_report, requests=calls)
    if args.history_output is not None:
        args.history_output.write_text(json.dumps(history, separators=(",", ":")), encoding="utf-8")
    print(json.dumps(report))


if __name__ == "__main__":
    main()
