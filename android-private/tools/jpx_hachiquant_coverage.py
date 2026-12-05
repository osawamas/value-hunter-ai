"""Measure JPX and Hachiquant coverage using local JPX reports and the free REST API."""
import argparse
from collections import Counter
from datetime import date
from decimal import Decimal
import json
import os
import re
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from jpx_daily_probe import CODE, MARKETS, ordinary_stocks, read_quotes
from jpx_valuation_probe import trading_date
from jpx_share_basis import load_rights_reports, missing_rights_months, share_basis_status
from jpx_daily_rights import load_daily_rights
from jpx_edinet_crosscheck import EdinetAudit

BASE = "https://hachiquant.com/api/v1"
PAGE_SIZE = 200
DOC_ID = re.compile(r"S[0-9A-Z]{7}")
MAX_100_SHARE_COST = 100_000
MAX_PER = 15
MAX_PBR = 1


class FilingMismatch(ValueError):
    """The source filing could not be verified for this finance row."""


def fetch(path):
    request = Request(BASE + path, headers={
        "Accept": "application/json",
        "User-Agent": "VALUE-HUNTER-AI coverage verification",
    })
    for attempt in range(2):
        try:
            with urlopen(request, timeout=20) as response:
                body = response.read(4_000_001)
                if len(body) > 4_000_000:
                    raise ValueError("Hachiquant response exceeded the size limit")
                return json.loads(body, parse_float=Decimal), response.headers.get("X-Data-As-Of")
        except HTTPError as error:
            wait = error.headers.get("Retry-After", "")
            if attempt or error.code != 429 or not wait.isdecimal() or int(wait) > 30:
                raise
            time.sleep(max(1.2, int(wait)))


def annual_rows():
    rows = {}
    total = None
    as_of = None
    for page in range(40):
        if page:
            time.sleep(1.2)
        offset = PAGE_SIZE * page
        payload, stamp = fetch(f"/screener?limit={PAGE_SIZE}&offset={offset}")
        if page == 0:
            total = payload["total"]
            as_of = date.fromisoformat(stamp)
            if type(total) is not int or not 1 <= total <= PAGE_SIZE * 40:
                raise ValueError("Unexpected number of Hachiquant company records")
        if stamp != as_of.isoformat() or payload["total"] != total or payload["offset"] != offset:
            raise ValueError("Hachiquant snapshot changed during pagination")
        items = payload["results"]
        if len(items) != min(PAGE_SIZE, total - offset):
            raise ValueError("Hachiquant returned an incomplete page")
        for row in items:
            ticker = row["ticker"]
            if not CODE.fullmatch(ticker) or ticker in rows:
                raise ValueError("Invalid or duplicate ticker in Hachiquant snapshot")
            rows[ticker] = row
        if len(rows) == total:
            return rows, as_of, page + 1
    raise ValueError("Hachiquant pagination did not finish")


def numeric(value):
    return type(value) in (int, Decimal) and Decimal(value).is_finite()


def summarize(stocks, prices, duplicates, rows, day):
    totals = {"all": Counter(), **{market: Counter() for market in MARKETS.values()}}
    for code, market in stocks.items():
        matched = rows.get(code)
        am, pm = prices.get(code, (None, None))
        close = pm if pm is not None else am
        flags = ["listed"]
        if matched is not None:
            flags.append("financial_row")
        if code not in duplicates and close is not None and close > 0:
            flags.append("close")
            if matched is not None and matched.get("currency") == "JPY" and matched.get("span") == "FY":
                metrics = matched["metrics"]
                eps, bps = metrics.get("eps"), metrics.get("bvps")
                if numeric(eps) and numeric(bps):
                    flags.append("close_and_eps_bps")
                    if eps > 0 and bps > 0:
                        flags.append("close_and_positive_eps_bps")
                        doc_id = matched.get("source_doc_id")
                        if isinstance(doc_id, str) and DOC_ID.fullmatch(doc_id):
                            flags.append("close_positive_and_source_id")
                            # The latest periodic filing may be newer than the annual source.
                            # This date is a diagnostic, never the annual source's filing date.
                            latest = matched.get("latest_filing_date")
                            if latest and date.fromisoformat(latest) < day:
                                flags.append("close_positive_source_and_latest_periodic_date_before_quote")
        for group in ("all", market):
            totals[group].update(flags)
    return {group: dict(counter) for group, counter in totals.items()}


def verify_filing_sample(code, row):
    time.sleep(1.2)
    filings, _ = fetch(f"/companies/{code}/filings?doc_type=120,130")
    doc_id = row["source_doc_id"]
    matching = [item for item in filings if item["doc_id"] == doc_id]
    if len(matching) != 1:
        raise FilingMismatch("Annual source filing is missing or duplicated")
    filing = matching[0]
    if (filing["sec_code"] != code + "0" or filing["period_end"] != row["period_end"]
            or filing.get("withdrawal_status") != "0" or filing.get("disclosure_status") == "2"):
        raise FilingMismatch("Annual metrics do not match the sampled filing identity")
    filed_on = date.fromisoformat(filing["date"])
    if filed_on <= date.fromisoformat(row["period_end"]):
        raise FilingMismatch("The sampled filing date does not follow the financial period")
    return {"code": code, "annual_source_id": doc_id, "actual_filing_date": filed_on.isoformat()}


def audit_budget(day, stocks, prices, duplicates, rows, sample_per_market, rights, daily_rights, edinet=None):
    affordable = Counter()
    preliminary = {market: [] for market in MARKETS.values()}
    for code, market in stocks.items():
        am, pm = prices.get(code, (None, None))
        close = pm if pm is not None else am
        if code in duplicates or close is None or not 0 < close * 100 <= MAX_100_SHARE_COST:
            continue
        affordable[market] += 1
        row = rows.get(code)
        if row is None or row.get("currency") != "JPY" or row.get("span") != "FY":
            continue
        eps, bps = row["metrics"].get("eps"), row["metrics"].get("bvps")
        if (numeric(eps) and numeric(bps) and eps > 0 and bps > 0
                and close <= eps * MAX_PER and close <= bps * MAX_PBR):
            preliminary[market].append(code)

    results = {}
    missing_by_month = Counter()
    missing_combinations = Counter()
    original_counts = Counter()
    for market, candidates in preliminary.items():
        counts = Counter()
        ordered = sorted(candidates)
        sample_size = min(len(ordered), sample_per_market)
        for position in range(sample_size):
            code = ordered[position * len(ordered) // sample_size]
            row = rows[code]
            doc_id = row.get("source_doc_id")
            if not isinstance(doc_id, str) or not DOC_ID.fullmatch(doc_id):
                counts["source_unverified"] += 1
                continue
            try:
                filing = verify_filing_sample(code, row)
            except FilingMismatch:
                counts["source_unverified"] += 1
                continue
            except HTTPError as error:
                if error.code != 404:
                    raise
                counts["source_unverified"] += 1
                continue

            filed_on = date.fromisoformat(filing["actual_filing_date"])
            if filed_on < day:
                counts["filed_before_quote"] += 1
                if edinet is not None:
                    try:
                        original_counts["attempted"] += 1
                        original_counts.update(key for key, verified in edinet.check(filing, row).items() if verified)
                    except (OSError, ValueError, KeyError):
                        original_counts["original_source_unavailable"] += 1
                period_end = date.fromisoformat(row["period_end"])
                status = share_basis_status(code, period_end, day, rights, daily_rights.get(code, ()))
                counts[status] += 1
                if status == "hold_rights_report_gap":
                    missing = missing_rights_months(period_end, day, rights[0])
                    missing_by_month.update(missing)
                    missing_combinations[", ".join(missing)] += 1
            else:
                counts["filed_on_or_after_quote"] += 1

        results[market] = {
            "within_100_share_budget": affordable[market],
            "preliminary_per_pbr_matches": len(candidates),
            "filings_sampled": sample_size,
            "filed_before_quote": counts["filed_before_quote"],
            "filed_on_or_after_quote": counts["filed_on_or_after_quote"],
            "source_unverified": counts["source_unverified"],
            "hold_share_basis_change": counts["hold_share_basis_change"],
            "hold_daily_share_notice": counts["hold_daily_share_notice"],
            "hold_daily_notice_conflict": counts["hold_daily_notice_conflict"],
            "hold_daily_rights_unclassified": counts["hold_daily_rights_unclassified"],
            "hold_rights_report_gap": counts["hold_rights_report_gap"],
            "no_share_change_in_supplied_reports": counts["no_share_change_in_supplied_reports"],
        }
    return {
        "quote_date": day.isoformat(),
        "edinet_original_audit": (dict(original_counts) if edinet is not None
                                  else {"status": "edinet_api_key_unconfigured"}),
        "share_basis_verified": False,
        "by_market": results,
        "gap_counts_by_month": dict(sorted(missing_by_month.items())),
        "gap_combinations": dict(sorted(missing_combinations.items())),
    }


MAX_CROSSCHECK_ROWS = 40
RIGHTS_GAP_AUDIT_ROWS = 5


def verified_valuation_rows(day, stocks, rows, rights, daily_rights, edinet, limit, batch=0, reviews=None):
    """Measure filing accuracy independently of eligibility for trading-day valuation."""
    if edinet is None:
        return {}, {"key_unconfigured": 1}
    candidates = []
    for code in set(stocks) & set(rows):
        row = rows[code]
        metrics = row.get("metrics", {})
        source = row.get("source_doc_id")
        if (row.get("currency") != "JPY" or row.get("span") != "FY"
                or not isinstance(source, str) or not DOC_ID.fullmatch(source)
                or not numeric(metrics.get("eps")) or not numeric(metrics.get("bvps"))):
            continue
        try:
            period = date.fromisoformat(row["period_end"])
            hint = date.fromisoformat(row["latest_filing_date"])
        except (KeyError, TypeError, ValueError):
            continue
        if 0 < (day - period).days <= 365 and period < hint < day:
            candidates.append((hint, code, period))
    candidates.sort()
    basis = {code: share_basis_status(code, period, day, rights, daily_rights.get(code, ()))
             for _, code, period in candidates}
    complete = [entry for entry in candidates if basis[entry[1]] == "no_share_change_in_supplied_reports"]
    counts = Counter({"eligible_finance_rows": len(candidates), "eligible_rights_verified": len(complete)})
    counts.update("rights_" + status for status in basis.values())
    if complete:
        candidates = complete
    else:
        # Retain a small source-quality sample when the available rights data
        # cannot support formal valuation of any candidate in this snapshot.
        limit = min(limit, RIGHTS_GAP_AUDIT_ROWS)
    pages = (len(candidates) + limit - 1) // limit
    start = (batch % pages) * limit if pages else 0
    counts["batch_offset"] = start
    verified = {}
    deadline = time.monotonic() + 155
    for hint, code, period in candidates[start:start + limit]:
        if time.monotonic() >= deadline:
            counts["time_budget_reached"] += 1
            break
        row = rows[code]
        metrics = row["metrics"]
        source = row["source_doc_id"]
        counts["attempted"] += 1
        try:
            filing = {"code": code, "annual_source_id": source, "actual_filing_date": hint.isoformat()}
            original = edinet.check(filing, row)
            if not original.get("filing_metadata_match"):
                # A quarterly filing can make the latest date differ from the annual source date.
                filing = verify_filing_sample(code, row)
                if date.fromisoformat(filing["actual_filing_date"]) >= day:
                    counts["publication_unverified"] += 1
                    continue
                original = edinet.check(filing, row)
            for field, confirmed in original.items():
                if confirmed is True:
                    counts[field] += 1
            if not all(original.get(field) is True for field in (
                    "filing_metadata_match", "full_year_verified", "per_share_facts_match",
                    "original_period_end_share_count_present")):
                counts["original_unverified"] += 1
                continue
        except HTTPError as error:
            counts[f"http_{error.code}"] += 1
            if error.code in (401, 403, 429, 503):
                break
            continue
        except (ValueError, OSError, KeyError, TypeError):
            counts["source_unverified"] += 1
            continue
        counts["original_rows_verified"] += 1
        published = date.fromisoformat(filing["actual_filing_date"])
        if hint != published:
            counts["newer_filing_requires_review"] += 1
            later_confirmed = False
            if time.monotonic() < deadline:
                details = {"status": "latest_source_unavailable"}
                stopped = False
                try:
                    details = edinet.review_newer(code, hint.isoformat(), period.isoformat(),
                                                  metrics["bvps"], original.get("annual_shares"))
                except HTTPError as error:
                    details = {"status": f"http_{error.code}"}
                    stopped = error.code in (401, 403, 429, 503)
                except (ValueError, OSError, KeyError, TypeError):
                    pass
                if reviews is not None:
                    reviews[code] = {"annual_doc_id": source, "later_date": hint.isoformat(), **details}
                later_confirmed = (details.get("status") == "latest_interim_reviewed"
                                   and details.get("shares") == "unchanged" and details.get("bps") == "unchanged")
                counts[details["status"]] += 1
                if details.get("bps_source") == "derived_from_ordinary_equity_and_bps_share_count":
                    counts["interim_bps_derived"] += 1
                if stopped:
                    break
            if not later_confirmed:
                continue
            counts["newer_filing_share_and_book_unchanged"] += 1
        if basis[code] != "no_share_change_in_supplied_reports":
            counts["share_basis_unverified"] += 1
            continue
        eps, bps = metrics["eps"], metrics["bvps"]
        if eps <= 0 or bps <= 0:
            counts["nonpositive_facts"] += 1
            continue
        verified[code] = {"eps": str(eps), "bps": str(bps), "filed": published.isoformat(),
                          "period_end": period.isoformat(), "edinet_doc": source}
    return verified, dict(counts)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("universe")
    parser.add_argument("reports", nargs="+")
    parser.add_argument("--check-filing", action="append", default=[])
    parser.add_argument("--budget-samples-per-market", type=int, choices=range(11), default=0)
    parser.add_argument("--rights-report", action="append", default=[], help="Local JPX monthly rights PDF")
    parser.add_argument("--daily-rights", action="append", default=[], help="Local JPX daily rights XLS")
    parser.add_argument("--valuation-output", type=Path, help="Private runner input to the Android audit")
    parser.add_argument("--batch-index", type=int, default=0)
    parser.add_argument("--later-filings-output", type=Path)
    args = parser.parse_args()
    stocks = ordinary_stocks(args.universe)
    rows, as_of, pages = annual_rows()
    for code in args.check_filing:
        if code not in stocks or code not in rows:
            parser.error("Requested filing sample is absent from one market universe")
    reports = {}
    latest = None
    for report in args.reports:
        day = trading_date(report)
        prices, duplicates = read_quotes(report, stocks)
        reports[day.isoformat()] = summarize(stocks, prices, duplicates, rows, day)
        if latest is None or day > latest[0]:
            latest = day, prices, duplicates
    if any(not result["all"].get("close_and_eps_bps") for result in reports.values()):
        raise ValueError("No JPX closes matched yen-denominated EPS and BPS")
    result = {
        "financial_snapshot_as_of": as_of.isoformat(),
        "financial_snapshot_rows": len(rows),
        "financial_snapshot_pages": pages,
        "historical_valuation_verified": False,
        "reports": reports,
        "sampled_annual_filings": [verify_filing_sample(code, rows[code]) for code in args.check_filing],
    }
    edinet_key = os.getenv("EDINET_API_KEY", "").strip()
    edinet = EdinetAudit(edinet_key) if edinet_key else None
    if args.budget_samples_per_market:
        day, prices, duplicates = latest
        result["budget_filing_audit"] = audit_budget(
            day, stocks, prices, duplicates, rows, args.budget_samples_per_market,
            load_rights_reports(args.rights_report), load_daily_rights(args.daily_rights),
            None if args.valuation_output else edinet,
        )
    if args.valuation_output:
        day, _, _ = latest
        reviews = {} if args.later_filings_output else None
        verified, counts = verified_valuation_rows(
            day, stocks, rows, load_rights_reports(args.rights_report), load_daily_rights(args.daily_rights),
            edinet, MAX_CROSSCHECK_ROWS, args.batch_index, reviews)
        args.valuation_output.write_text(json.dumps({"day": day.isoformat(), "rows": verified}), encoding="utf-8")
        if args.later_filings_output:
            args.later_filings_output.write_text(json.dumps(reviews, indent=2), encoding="utf-8")
        result["valuation_input_audit"] = {"verified_rows": len(verified), **counts}
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
