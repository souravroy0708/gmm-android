#!/usr/bin/env python3
"""Checks app/src/main/assets/organic_tips.tsv (daily 10 AM / 7 PM organic tip notifications).

    python3 scripts/check_tips.py

Rules: id<TAB>cta<TAB>English<TAB>Bengali; ids unique (never renumber, add new tips at the end);
cta one of the codes DailyTips.kt knows; no duplicate texts; short enough for a notification.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TIPS = ROOT / "app/src/main/assets/organic_tips.tsv"
CODE = ROOT / "app/src/main/java/com/gmmdistributors/app/DailyTips.kt"

codes = set(re.findall(r'"([A-Z]+)" to Cta\(', CODE.read_text(encoding="utf-8")))
problems, ids, en_seen, bn_seen = [], set(), set(), set()
for n, line in enumerate(TIPS.read_text(encoding="utf-8").splitlines(), 1):
    if not line.strip() or line.startswith("#"):
        continue
    f = line.split("\t")
    if len(f) != 4:
        problems.append(f"line {n}: needs 4 tab-separated columns, has {len(f)}")
        continue
    tid, cta, en, bn = f
    if not tid.isdigit() or int(tid) in ids:
        problems.append(f"line {n}: id '{tid}' missing or used twice")
    ids.add(int(tid) if tid.isdigit() else -n)
    if cta not in codes:
        problems.append(f"line {n}: cta '{cta}' unknown (use {', '.join(sorted(codes))})")
    for text, seen, lang in ((en, en_seen, "English"), (bn, bn_seen, "Bengali")):
        if not text.strip():
            problems.append(f"line {n}: {lang} text empty")
        elif text in seen:
            problems.append(f"line {n}: {lang} text repeats an earlier tip")
        elif len(text) > 220:
            problems.append(f"line {n}: {lang} text longer than 220 characters")
        seen.add(text)
if problems:
    print("\n".join(problems), file=sys.stderr)
    sys.exit(1)
print(f"{TIPS.name}: OK, {len(ids)} tips = {len(ids) / 2:.0f} days without a repeat at 2 a day")
