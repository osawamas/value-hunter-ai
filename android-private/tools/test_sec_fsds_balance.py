from datetime import date
from io import BytesIO
import unittest
from zipfile import ZipFile

from sec_fsds_balance import extract


class SecFsdsBalanceTest(unittest.TestCase):
    def test_consolidated_only_and_no_conflicted_or_future_facts(self):
        accession = "0000001234-26-000001"
        later = "0000001234-26-000002"
        with ZipFile(BytesIO(), "w") as bundle:
            bundle.writestr("sub.txt", "adsh\tform\taccepted\tfiled\tperiod\tcik\n"
                            f"{accession}\t10-Q\t2026-11-08 16:00:00.000\t20261108\t20260930\t1234\n"
                            f"{later}\t10-Q\t20261127170000\t20261127\t20260930\t1234\n")
            bundle.writestr("pre.txt", "adsh\tstmt\ttag\tversion\n" + "".join(
                f"{key}\tBS\t{tag}\tus-gaap/2026\n" for key in (accession, later)
                for tag in ("StockholdersEquity", "Assets", "Liabilities")))
            bundle.writestr("num.txt", "adsh\ttag\tversion\tddate\tqtrs\tuom\tcoreg\tvalue\n" + "".join(
                f"{key}\t{tag}\tus-gaap/2026\t20260930\t0\tUSD\t{coreg}\t{value}\n"
                for key, tag, coreg, value in (
                    (accession, "StockholdersEquity", "", 100),
                    (accession, "Assets", "", 200),
                    (accession, "Assets", "", 220),
                    (accession, "Liabilities", "subsidiary", 99),
                    (later, "StockholdersEquity", "", 999),
                )))
            data = extract(bundle, date(2026, 11, 27))
        self.assertEqual(set(data["1234"]), {"StockholdersEquity"})
        self.assertEqual(data["1234"]["StockholdersEquity"]["USD"][0]["val"], "100")
