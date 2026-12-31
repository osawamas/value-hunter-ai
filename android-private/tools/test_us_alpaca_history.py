from datetime import date, timedelta
from decimal import Decimal
import sqlite3
import unittest

from us_alpaca_history import DownloadBudget, collect, pages, schema, update_batch, valuation_history, price_shock, collect_short_shocks


class HistoryCollectionTest(unittest.TestCase):
    def test_short_history_first_across_universe(self):
        day = date(2026, 11, 27)
        days = sorted(day - timedelta(days=n) for n in range(35)
                      if (day - timedelta(days=n)).weekday() < 5)
        calls = []
        symbols = ["S%03d" % i for i in range(101)]
        def fetch(start, end, batch, token):
            calls.append(list(batch))
            self.assertLessEqual((end-start).days, 45)
            return {"bars": {code: [{"t": d.isoformat()+"T05:00:00Z",
                                     "c": 90 if code != "IWV" and d == day else 100}
                                    for d in days] for code in batch}, "next_page_token": None}
        shocks, report = collect_short_shocks(symbols, day, fetch)
        self.assertEqual(calls[0], ["IWV"])
        self.assertEqual(report["completed"], 101)
        self.assertEqual(len(shocks), 101)
        self.assertTrue(all(row["shock"] for row in shocks.values()))

    def test_price_shock_without_financial_data(self):
        day = date(2026, 11, 27)
        days = sorted(day - timedelta(days=n) for n in range(9)
                      if (day - timedelta(days=n)).weekday() < 5)
        series = [(session, Decimal("100")) for session in days]
        series[-1] = (day, Decimal("88"))
        result = price_shock(series, set(days), day)
        self.assertTrue(result["shock"])
        self.assertEqual(Decimal(result["one_day"]), Decimal("-0.12"))
        self.assertIsNone(price_shock(series[:-1], set(days), day))
        self.assertIsNone(price_shock(series[:2] + series[3:], set(days), day))
        self.assertFalse(price_shock([(session, Decimal("100")) for session in days], set(days), day)["shock"])

    def test_relative_decline_uses_only_pre_event_volatility(self):
        day = date(2026, 11, 27)
        days = sorted(day - timedelta(days=n) for n in range(40)
                      if (day - timedelta(days=n)).weekday() < 5)[-21:]
        quiet = [(session, Decimal("100") + Decimal(i % 2)) for i, session in enumerate(days)]
        quiet[-1] = (day, Decimal("95"))
        result = price_shock(quiet, set(days), day)
        self.assertTrue(result["relative_shock"])
        self.assertTrue(result["shock"])
        noisy = [(session, Decimal("100") + Decimal(10 * (i % 2))) for i, session in enumerate(days)]
        noisy[-1] = (day, Decimal("104"))
        self.assertFalse(price_shock(noisy, set(days), day)["shock"])
        self.assertNotIn("relative_shock", price_shock(quiet[-6:], set(days), day))

    def test_resumes_at_the_first_uncommitted_batch(self):
        day = date(2026, 11, 27)
        with sqlite3.connect(":memory:") as db:
            symbols = [f"S{i:02}" for i in range(25)]
            calls = []

            def fetch(start, end, batch, token):
                calls.append(batch)
                if len(calls) == 2:
                    raise DownloadBudget()
                return {"bars": {}, "next_page_token": None}

            first, _ = collect(db, symbols, day, fetch)
            self.assertEqual(first["request_complete"], 23)
            self.assertEqual(first["symbols_with_bars"], 0)
            second, _ = collect(db, symbols, day, fetch)
            self.assertEqual(second["request_complete"], 25)
            self.assertEqual(calls[-1], ["S23", "S24"])

    def test_rebuilds_on_rebased_overlap(self):
        day = date(2026, 11, 27)
        previous = date(2026, 11, 26)
        old_start = date(2021, 11, 27)
        with sqlite3.connect(":memory:") as db:
            schema(db)
            db.execute("INSERT INTO close VALUES ('AAPL','2026-11-25','200')")
            calls = []

            def fetch(start, end, batch, token):
                calls.append(start)
                return {"bars": {"AAPL": [{"t": "2026-11-25T05:00:00Z", "c": 100}]},
                        "next_page_token": None}

            update_batch(db, ["AAPL"], old_start, day, previous, fetch)
            self.assertEqual(calls[-1], old_start)
            self.assertEqual(len(calls), 2)
            self.assertEqual(Decimal(db.execute("SELECT value FROM close").fetchone()[0]), Decimal("100"))

    def test_rejects_repeated_pagination_tokens(self):
        day = date(2026, 11, 27)
        with self.assertRaises(ValueError):
            pages(day, day, ["AAPL"], lambda *_: {"bars": {}, "next_page_token": "repeat"})

    def test_selects_one_year_for_a_recent_listing_but_rejects_gaps(self):
        day = date(2026, 11, 27)
        days = sorted(day - timedelta(days=n) for n in range(366)
                      if (day - timedelta(days=n)).weekday() < 5)
        rows = {("IWV", session): Decimal("100") for session in days}
        rows.update({("NEW", session): Decimal("90") for session in days})
        self.assertEqual(valuation_history(rows, ["NEW"], "IWV", day, adaptive=True)["eligible_horizons"],
                         {"NEW": 1})
        for session in days[20:33]:
            del rows["NEW", session]
        self.assertEqual(valuation_history(rows, ["NEW"], "IWV", day, adaptive=True)["eligible_horizons"], {})
