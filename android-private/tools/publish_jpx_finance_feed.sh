#!/usr/bin/env bash
set -euo pipefail
branch=jpx-finance-feed
candidate=$(realpath "$1")
mode=${2:-refresh}
folder=$(mktemp -d)
trap 'git worktree remove --force "$folder" 2>/dev/null || true; rmdir "$folder" 2>/dev/null || true' EXIT
if git ls-remote --exit-code --heads origin "$branch" >/dev/null; then
    if [[ "$mode" == initial ]]; then exit 0; fi
    git fetch origin "refs/heads/$branch"
    git worktree add --detach "$folder" FETCH_HEAD
else
    git worktree add --detach --no-checkout "$folder"
    git -C "$folder" switch --orphan "$branch"
fi
python3 - "$folder/finance.json" "$candidate" <<'PY'
import datetime as dt
import json
import re
import sys
from pathlib import Path

target, incoming = map(Path, sys.argv[1:])
payload = json.loads(incoming.read_text())
if payload["schema"] != 1 or not 0 < len(payload["rows"]) <= 5000:
    raise SystemExit("Invalid official finance snapshot")
rows = json.loads(target.read_text())["rows"] if target.is_file() else {}
for code, row in payload["rows"].items():
    if not re.fullmatch(r"[0-9][0-9A-Z]{3}", code) or not re.fullmatch(
        rf"https://www2\.jpx\.co\.jp/disc/{code}0/[0-9]+_tse-a(?:ce|ne)[A-Za-z0-9-]+-ixbrl\.htm",
        row["source"],
    ):
        raise SystemExit(f"Invalid official issuer provenance {code}")
    if row.get("hold") != "" or row.get("parser_version") != 5:
        raise SystemExit("Unverified filing row")
    previous = rows.get(code)
    if previous is None or (row["checked"] >= previous["checked"] and row["released"] >= previous["released"]):
        rows[code] = row
cutoff = dt.datetime.now(dt.timezone.utc).date() - dt.timedelta(days=400)
rows = {code: row for code, row in rows.items() if dt.date.fromisoformat(row["end"]) >= cutoff}
if not 0 < len(rows) <= 5000:
    raise SystemExit("Invalid merged row count")
target.write_text(json.dumps({"schema": 1, "rows": rows}, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n")
print(f"Official JPX finance feed: {len(rows)} rows")
PY
git -C "$folder" add finance.json
if git -C "$folder" diff --cached --quiet; then exit 0; fi
git -C "$folder" -c user.name=github-actions -c user.email=41898282+github-actions[bot]@users.noreply.github.com \
    commit -m 'Refresh verified JPX issuer facts [skip ci]'
git -C "$folder" push origin "HEAD:refs/heads/$branch"
