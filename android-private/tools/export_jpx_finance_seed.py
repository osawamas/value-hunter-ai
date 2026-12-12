#!/usr/bin/env python3
"""Export official JPX filing rows from the existing Android audit cache."""
import json
import re
import sys
import xml.etree.ElementTree as ET
from datetime import date
from pathlib import Path

source, target = map(Path, sys.argv[1:])
rows = {}
for item in ET.parse(source).getroot().findall("string"):
    key = item.get("name", "")
    if not re.fullmatch(r"annual-[0-9][0-9A-Z]{3}", key):
        continue
    code = key.removeprefix("annual-")
    row = json.loads(item.text or "{}")
    if row.get("hold") != "" or row.get("parser_version") != 5:
        continue
    if not re.fullmatch(rf"https://www2\.jpx\.co\.jp/disc/{code}0/[0-9]+_tse-a(?:ce|ne)[A-Za-z0-9-]+-ixbrl\.htm",
                        row.get("source", "")):
        continue
    if not (date.fromisoformat(row["end"]) < date.fromisoformat(row["released"]) <= date.fromisoformat(row["checked"])):
        continue
    row.pop("events", None)
    rows[code] = row

if not 0 < len(rows) <= 5000:
    raise SystemExit("No usable official JPX finance rows or cache exceeds the Android limit")
target.write_text(json.dumps({"schema": 1, "rows": rows}, ensure_ascii=False), encoding="utf-8")
print(f"Official JPX finance rows packaged: {len(rows)}")
