"""One-session JPX shock audit; raw closes are never assumed split adjusted."""
import argparse
from datetime import date, timedelta
from decimal import Decimal
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.error import HTTPError

from jpx_daily_probe import ordinary_stocks, read_quotes
from jpx_daily_sources import REPORT_ROOT, REPORT_LIMIT
from jpx_rights_sources import download, verified_rapid_exclusions
from jpx_valuation_probe import trading_date


def classify(stocks, previous, latest, excluded):
    candidates = {}
    comparable = []
    for code in sorted(stocks):
        if code in excluded:
            continue
        # Do not substitute the morning close for a missing afternoon close.
        before = previous.get(code, (None, None))[1]
        after = latest.get(code, (None, None))[1]
        if before is None or after is None or before <= 0 or after <= 0:
            continue
        comparable.append(code)
        change = after / before - 1
        if change <= Decimal("-0.08"):
            candidates[code] = {"close": str(after), "one_day": str(change)}
    return {"scope": len(stocks), "assessable": len(comparable), "assessable_codes": comparable,
            "event_excluded": len(set(stocks) & set(excluded)),
            "candidates": len(candidates), "by_code": candidates}


def probe(universe, latest_pdf):
    latest_day = trading_date(latest_pdf)
    stocks = ordinary_stocks(universe)
    with TemporaryDirectory() as tmp:
        stage = Path(tmp)
        previous_pdf = stage / "previous.pdf"
        for offset in range(1, 8):
            previous_day = latest_day - timedelta(days=offset)
            if previous_day.weekday() >= 5:
                continue
            url = f"{REPORT_ROOT}/{previous_day:%Y%m}/stq_{previous_day:%Y%m%d}.pdf"
            try:
                previous_pdf.write_bytes(download(url, limit=REPORT_LIMIT))
            except HTTPError as error:
                if error.code != 404:
                    raise
                continue
            if trading_date(previous_pdf) != previous_day:
                raise ValueError("Previous official PDF date mismatch")
            break
        else:
            raise ValueError("Previous JPX report unavailable")
        # The official rights catalog must certify both exact publication dates.
        rights = verified_rapid_exclusions(previous_day, latest_day, stage)
        # Return contract checked below; do not accept an unverified empty list.
        if isinstance(rights, dict):
            if rights.get("previousDay") != previous_day.isoformat() or rights.get("latestDay") != latest_day.isoformat():
                raise ValueError("Rights interval mismatch")
            excluded = set(rights["excludedCodes"])
        else:
            raise ValueError("Unexpected rights verification record")
        previous, _ = read_quotes(previous_pdf, stocks)
        latest, _ = read_quotes(latest_pdf, stocks)
        report = classify(stocks, previous, latest, excluded)
        report.update({"status": "exploration_only", "previous_day": previous_day.isoformat(),
                       "trade_date": latest_day.isoformat(), "source": "JPX official daily PDF",
                       "threshold": "-0.08", "rights": rights["sources"]})
        return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("universe", type=Path)
    parser.add_argument("latest_pdf", type=Path)
    args = parser.parse_args()
    print(json.dumps(probe(args.universe, args.latest_pdf)))
