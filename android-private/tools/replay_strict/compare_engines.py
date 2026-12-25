"""Compare actual baseline and current Java outputs from the same frozen sample."""
import json
import sys
from pathlib import Path

from strict_compare import compare, digest


def main(input_path, before_path, after_path, baseline_sha, candidate_sha):
    frozen = json.loads(Path(input_path).read_text())
    targets = frozen["targets"]
    keys = [f"{row['exchange']}:{row['cik']}:{row['symbol']}" for row in targets]
    metadata = {
        "day": frozen["day"], "source": "Alpaca SIP sample",
        "expected_scope_count": len(keys), "scope_sha256": digest(sorted(keys)),
        "quote_sha256": digest(frozen["quotes"]), "financial_sha256": digest(frozen["facts"]),
        "split_sha256": digest(frozen["splits"]), "fx_sha256": digest(frozen["fx"]),
        "history_sha256": digest(frozen.get("history")),
        "settings_sha256": digest({"budget_yen": 100000, "thresholds": [60, 75, 85], "activity_audit": True}),
    }

    def adapt(path, revision):
        result = json.loads(Path(path).read_text())
        if result.get("sample_targets") != targets or result.get("session") != frozen["day"]:
            raise ValueError("Engine target universe mismatch")
        meter = result["minimum_evidence_comparison"]["after_meter"]
        if set(meter) - set(keys):
            raise ValueError("Unknown meter identity")
        holds = result.get("baseline_holds_by_symbol", {})
        rows = [
            {**target, "day": frozen["day"], "meter": meter.get(key),
             "hold": None if key in meter else holds.get(target["symbol"], "no_formal_meter")}
            for target, key in zip(targets, keys)
        ]
        return {**metadata, "schema": "vh-replay-v2", "engine_sha": revision, "rows": rows}

    before, after = adapt(before_path, baseline_sha), adapt(after_path, candidate_sha)
    output = compare(before, after, {**metadata, "keys": keys})
    # Public artifacts retain an outcome audit, never raw provider inputs.
    for row in output["rows"]:
        row.pop("before_meter", None)
        row.pop("after_meter", None)
    return {**output, "before_engine": baseline_sha, "after_engine": candidate_sha, "input": metadata}


if __name__ == "__main__":
    print(json.dumps(main(*sys.argv[1:]), ensure_ascii=False))
