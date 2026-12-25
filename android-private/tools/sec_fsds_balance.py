"""Extract verifiable same-filing consolidated balance facts from the SEC quarterly ZIP."""
import argparse
import csv
from datetime import date, datetime
from decimal import Decimal, InvalidOperation
import io
import json
import re
from zipfile import ZipFile

TAGS = {"StockholdersEquity": "USD", "Assets": "USD", "Liabilities": "USD",
        "CashAndCashEquivalentsAtCarryingValue": "USD", "CommonStockSharesOutstanding": "shares"}


def table(bundle, name):
    with bundle.open(name + ".txt") as source:
        yield from csv.DictReader(io.TextIOWrapper(source, encoding="utf-8-sig"), delimiter="\t")


def extract(bundle, session):
    submissions = {}
    for row in table(bundle, "sub"):
        if row["form"] not in ("10-K", "10-Q") or not re.fullmatch(r"\d{10}-\d{2}-\d{6}", row["adsh"]):
            continue
        try:
            stamp = row["accepted"]
            accepted = (datetime.fromisoformat(stamp) if "-" in stamp
                        else datetime.strptime(stamp, "%Y%m%d%H%M%S")).date()
            filed = datetime.strptime(row["filed"], "%Y%m%d").date()
            period = datetime.strptime(row["period"], "%Y%m%d").date()
            cik = int(row["cik"])
        except ValueError:
            continue
        if cik > 0 and period <= filed <= accepted < session and (session - period).days <= 150:
            submissions[row["adsh"]] = cik, filed, row["form"], row["period"]
    presented = {(r["adsh"], r["tag"], r["version"]) for r in table(bundle, "pre")
                 if r["adsh"] in submissions and r["stmt"] == "BS" and r["tag"] in TAGS}
    facts = {}
    conflicts = set()
    for row in table(bundle, "num"):
        accession, tag, version = row["adsh"], row["tag"], row["version"]
        key = accession, tag, version
        if key not in presented or not re.fullmatch(r"us-gaap/\d{4}", version):
            continue
        cik, filed, form, period = submissions[accession]
        if (row["ddate"] != period or row["qtrs"] != "0" or row["uom"] != TAGS[tag]
                or row.get("coreg") or row.get("segments") or row.get("dimh")):
            continue
        try:
            parsed = Decimal(row["value"])
        except InvalidOperation:
            continue
        if not parsed.is_finite() or parsed.copy_abs() > Decimal("1e18"):
            continue
        if TAGS[tag] == "shares" and (parsed <= 0 or parsed != parsed.to_integral_value()):
            continue
        fact = dict(accn=accession, filed=filed.isoformat(), form=form,
                    end=datetime.strptime(period, "%Y%m%d").date().isoformat(), val=str(parsed))
        identity = cik, accession, tag
        if identity in facts and Decimal(facts[identity]["val"]) != parsed:
            conflicts.add(identity)
        facts[identity] = fact
    result = {}
    for (cik, accession, tag), item in facts.items():
        if (cik, accession, tag) not in conflicts:
            result.setdefault(str(cik), {}).setdefault(tag, {}).setdefault(TAGS[tag], []).append(item)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive")
    parser.add_argument("session", type=date.fromisoformat)
    args = parser.parse_args()
    with ZipFile(args.archive) as archive:
        print(json.dumps(extract(archive, args.session), separators=(",", ":")))
