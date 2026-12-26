"""Cross-check a measure ledger against fresh-connection visibility samples."""
import csv
import json
import math
import sys
from pathlib import Path
from uuid import UUID
from faults import sql

with open(sys.argv[1]) as f:
    accepted = {row[2] for row in csv.reader(f) if row[1] == "202"}
with open(sys.argv[2]) as f:
    observed = {item["job"]: item["upperMs"] for item in map(json.loads, f)}
# Compare only first promotions of delayed jobs. Derive the run ID from the
# generated ledger basename and validate it before interpolating into SQL.
run = UUID(Path(sys.argv[1]).name.split("-measure.csv")[0])
delayed = set(sql(f"""select id from jobs where idempotency_key like '{run}-measure-%'
    and scheduled_at is not null""").splitlines())
expected = delayed & accepted
values = sorted(observed[j] for j in expected & observed.keys())
print("eligible",len(expected),"observed",len(values),"unacknowledged",len(delayed-expected))
if not expected:
    raise SystemExit("No eligible jobs")
# Bound the population without assuming that missing observations are fast.
print("visible by 1s", sum(value <= 1000 for value in values), "of", len(expected))
if len(values) != len(expected):
    print("Incomplete coverage. Treating every missing delay as infinite.")
    values.extend([math.inf] * (len(expected)-len(values)))
print("upper bounds ms P50/P95/P99", [values[math.ceil(len(values)*p)-1] for p in (.5,.95,.99)])
